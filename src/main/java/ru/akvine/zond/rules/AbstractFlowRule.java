package ru.akvine.zond.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.AnalysisCoverage;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.FlowAnalysis.Finding;
import ru.akvine.zond.rules.flow.SmtOptions;
import ru.akvine.zond.rules.support.ErrorPath;
import ru.akvine.zond.rules.support.Nodes;

/**
 * Правило, которое берет находки из анализа потока данных. Сам анализ один на все такие правила
 * и выполняется один раз за сканирование
 */
public abstract class AbstractFlowRule extends AbstractRule implements ProjectRule {
    private SmtOptions smt = SmtOptions.DEFAULT;

    @Autowired
    public void configureSmt(Environment environment) {
        smt = SmtOptions.from(environment);
    }

    /**
     * @return виды находок анализа, о которых сообщает правило
     */
    private static final String DECLARED_NOT_NULL = "параметр помечен @NonNull";
    // 'jar' может быть null (значение проверено на null на строке 12)
    private static final Pattern CHECKED_ELSEWHERE =
            Pattern.compile("^'([\\w.]+)' может быть null \\(значение проверено на null на строке (\\d+)\\)");

    // 'protocol' может быть null (задано как null на строке 91)
    private static final Pattern ASSIGNED_NULL =
            Pattern.compile("^'(\\w+)' может быть null \\(задано как null на строке (\\d+)\\)");

    protected abstract Set<FlowAnalysis.Kind> kinds();

    public static Set<FlowAnalysis.Kind> requestedBy(List<Rule> rules) {
        return rules.stream()
                .filter(AbstractFlowRule.class::isInstance)
                .map(AbstractFlowRule.class::cast)
                .flatMap(rule -> rule.kinds().stream())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    // Значение, вычисленное по всем путям, - факт; "на одном из путей" - только вероятность
    private static final Set<FlowAnalysis.Kind> CERTAIN = Set.of(
            FlowAnalysis.Kind.NULL_DEREFERENCE,
            FlowAnalysis.Kind.CONSTANT_CONDITION,
            FlowAnalysis.Kind.UNREACHABLE_CODE,
            FlowAnalysis.Kind.DIVISION_BY_ZERO,
            FlowAnalysis.Kind.INVALID_RANDOM_RANGE,
            FlowAnalysis.Kind.NON_FINITE_ARITHMETIC,
            FlowAnalysis.Kind.EMPTY_OPTIONAL,
            FlowAnalysis.Kind.NULL_STREAM_ELEMENT);

    @Override
    public Confidence confidence() {
        return CERTAIN.containsAll(kinds()) ? Confidence.CONFIRMED : Confidence.PROBABLE;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        return checkProject(sourceFiles, kinds());
    }

    public List<Violation> checkProject(List<SourceFile> sourceFiles, Set<FlowAnalysis.Kind> requested) {
        ErrorPath paths = explainPaths() ? new ErrorPath(sourceFiles) : null;
        return FlowAnalysis.findingsForRules(sourceFiles, smt, requested, kinds())
                .filter(located -> !isGuardedThroughVariable(located.finding()))
                .filter(located -> !isUsedUnderAssignmentCondition(located.finding()))
                .map(located -> {
                    FlowAnalysis.Finding finding = located.finding();
                    FindingEvidence.Kind basis = finding.cause() == null
                            ? FindingEvidence.Kind.FLOW : FindingEvidence.Kind.CALL_CHAIN;
                    Finding root = finding;
                    List<FindingEvidence.Origin> origins = finding.cause() == null ? List.of() : new java.util.ArrayList<>();
                    while (root.cause() != null) {
                        root = root.cause();
                        Node site = root.node();
                        if (site.findCompilationUnit().orElse(null) == located.file().unit()) {
                            origins.add(FindingEvidence.Origin.at(located.file().path(), site));
                        } else {
                            AnalysisCoverage.origin(site).ifPresent(origins::add);
                        }
                    }
                    Violation violation = violation(located.file(), finding.node(), finding.message())
                            .withEvidence(FindingEvidence.at(finding.node(), basis, origins));
                    Optional<AnalysisRun> run = ru.akvine.zond.models.AnalysisRun.of(finding.node());
                    if (run.isPresent()) {
                        run.get().cause(violation, root.origin() != null ? root.origin() : root.node());
                    }
                    if (paths != null) {
                        violation = violation.withSteps(paths.flow(finding));
                    }
                    // Аннотация - обещание тех, кто вызывает метод, а не гарантия: защитную
                    // проверку такого
                    // параметра оставляют намеренно
                    if (finding.kind() == FlowAnalysis.Kind.CONSTANT_CONDITION
                            && finding.message().contains(DECLARED_NOT_NULL)) {
                        return violation.withConfidence(Confidence.SUSPICION);
                    }
                    // Часть находок анализ считает достовернее, чем правило в целом
                    Confidence own = finding.confidence();
                    return own == null ? violation : violation.withConfidence(own);
                })
                .toList();
    }

    /**
     * Проверка на null спрятана в значении другой переменной, и к объекту обращаются только под ее защитой:
     * <pre>
     * JarEntry entry = name != null && jar != null ? jar.getJarEntry(name) : null;
     * if (entry != null) { jar.getInputStream(entry); }
     * </pre>
     * Анализ хода выполнения такую связь двух переменных не видит и считает, что jar может быть null
     */
    private boolean isGuardedThroughVariable(FlowAnalysis.Finding finding) {
        Matcher evidence = CHECKED_ELSEWHERE.matcher(finding.message());
        if (finding.kind() != FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE || !evidence.find()) {
            return false;
        }
        String checked = evidence.group(1);
        int line = Integer.parseInt(evidence.group(2));
        Node use = finding.node();
        return Nodes.enclosingCallable(use).stream()
                .flatMap(callable -> callable.findAll(BinaryExpr.class).stream())
                .filter(check -> check.getBegin()
                                .filter(position -> position.line == line)
                                .isPresent()
                        && check.toString().contains(checked))
                .map(check -> check.findAncestor(VariableDeclarator.class))
                .flatMap(Optional::stream)
                .anyMatch(guard -> isUnderGuard(use, guard.getNameAsString()));
    }

    /**
     * Значение бывает null только при том же условии, под которым к нему не обращаются:
     * <pre>
     * Protocol protocol = position != null ? manager.getProtocol(position) : null;
     * if (position != null) { protocol.send(command); }
     * </pre>
     * Анализ хода выполнения не связывает два одинаковых условия и считает, что protocol может быть null
     */
    private boolean isUsedUnderAssignmentCondition(FlowAnalysis.Finding finding) {
        Matcher evidence = ASSIGNED_NULL.matcher(finding.message());
        if (finding.kind() != FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE || !evidence.find()) {
            return false;
        }
        String name = evidence.group(1);
        int line = Integer.parseInt(evidence.group(2));
        Node use = finding.node();
        Optional<Node> callable = Nodes.enclosingCallable(use);
        if (callable.isEmpty()) {
            return false;
        }
        for (ConditionalExpr choice : callable.get().findAll(ConditionalExpr.class)) {
            boolean here =
                    choice.getBegin().filter(position -> position.line == line).isPresent();
            boolean nullOtherwise = Nodes.unwrap(choice.getElseExpr()).isNullLiteralExpr();
            if (here
                    && nullOtherwise
                    && isValueOf(choice, name)
                    && isUnderCondition(use, Nodes.unwrap(choice.getCondition()).toString())) {
                return true;
            }
        }
        return false;
    }

    // Тернарное выражение - начальное значение переменной либо то, что ей присваивают
    private boolean isValueOf(ConditionalExpr choice, String name) {
        Node holder = choice.getParentNode().orElse(null);
        while (holder instanceof EnclosedExpr) {
            holder = holder.getParentNode().orElse(null);
        }
        if (holder instanceof VariableDeclarator variable) {
            return variable.getNameAsString().equals(name);
        }
        return holder instanceof AssignExpr assign
                && assign.getTarget().toString().equals(name);
    }

    // Обращение стоит в ветке if (условие) { ... }, в "условие ? ... : ..." либо справа от "условие && ..."
    private boolean isUnderCondition(Node use, String condition) {
        Node current = use;
        Node parent = use.getParentNode().orElse(null);
        while (parent != null) {
            if (parent instanceof IfStmt check
                    && current == check.getThenStmt()
                    && Nodes.unwrap(check.getCondition()).toString().equals(condition)) {
                return true;
            }
            if (parent instanceof ConditionalExpr choice
                    && current == choice.getThenExpr()
                    && Nodes.unwrap(choice.getCondition()).toString().equals(condition)) {
                return true;
            }
            if (parent instanceof BinaryExpr both
                    && both.getOperator() == BinaryExpr.Operator.AND
                    && current == both.getRight()
                    && Nodes.unwrap(both.getLeft()).toString().equals(condition)) {
                return true;
            }
            current = parent;
            parent = parent.getParentNode().orElse(null);
        }
        return false;
    }

    // Обращение стоит внутри if с этой переменной в условии либо после if с ней, который завершает метод
    private boolean isUnderGuard(Node use, String guard) {
        Node current = use;
        Node parent = use.getParentNode().orElse(null);
        while (parent != null) {
            if (parent instanceof IfStmt condition
                    && current != condition.getCondition()
                    && mentions(condition.getCondition(), guard)) {
                return true;
            }
            if (parent instanceof BlockStmt block && exitsEarlierOn(block, current, guard)) {
                return true;
            }
            current = parent;
            parent = parent.getParentNode().orElse(null);
        }
        return false;
    }

    private boolean exitsEarlierOn(BlockStmt block, Node current, String guard) {
        for (Statement statement : block.getStatements()) {
            if (statement == current) {
                return false;
            }
            if (statement instanceof IfStmt check
                    && mentions(check.getCondition(), guard)
                    && check.getThenStmt()
                            .findFirst(
                                    Statement.class,
                                    exit -> exit.isReturnStmt()
                                            || exit.isThrowStmt()
                                            || exit.isContinueStmt()
                                            || exit.isBreakStmt())
                            .isPresent()) {
                return true;
            }
        }
        return false;
    }

    private boolean mentions(Node condition, String variable) {
        return condition
                .findFirst(NameExpr.class, name -> name.getNameAsString().equals(variable))
                .isPresent();
    }
}
