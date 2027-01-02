package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

@Component
public class RepeatedDecodingRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.REPEATED_DECODING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный разбор одной строки JSON, Base64 или hex в цикле и в последовательных вызовах";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        return new Analysis(sources).scan(sources);
    }

    public record Read(Decoding decoding, MethodCallExpr site, Node input, List<MethodCallExpr> path) {
        public BlockStmt straightLine() {
            Statement statement = site.findAncestor(Statement.class).orElse(null);
            if (statement == null || !(statement.isExpressionStmt() || statement.isReturnStmt())
                    || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)) {
                return null;
            }
            for (Node node = site; node != statement; node = node.getParentNode().orElseThrow()) {
                if (node instanceof Expression expression && (expression.isConditionalExpr()
                        || expression.isLambdaExpr() || expression.isBinaryExpr() && switch (expression.asBinaryExpr().getOperator()) {
                            case OR, AND -> true;
                            default -> false;
                        })) {
                    return null;
                }
            }
            return block;
        }
    }

    public final class Analysis {
        private static final int MAX_DEPTH = 6;
        private static final int MAX_ROUTES = 128;
        private final Map<CompilationUnit, SourceFile> files = new IdentityHashMap<>();
        private final Map<Node, List<Read>> previous = new IdentityHashMap<>();
        private final MembershipIterations loops;
        private final CallGraph.Incoming incoming;
        private final List<Violation> findings = new ArrayList<>();
        private int remaining;

        public Analysis(List<SourceFile> sources) {
            loops = new MembershipIterations(new MembershipBounds(sources), targetJava());
            incoming = CallGraph.unambiguousIncoming(sources);
            sources.forEach(file -> files.put(file.unit(), file));
        }

        public List<Violation> scan(List<SourceFile> sources) {
            for (SourceFile source : sources) {
                for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                    Decoding decoding = Decoding.of(call);
                    if (decoding != null) {
                        remaining = MAX_ROUTES;
                        visit(decoding, call, call.getArgument(0), List.of());
                    }
                }
            }
            return findings;
        }

        public void visit(Decoding decoding, MethodCallExpr site, Expression input, List<MethodCallExpr> path) {
            if (--remaining < 0 || !ActiveInvocations.active(site)) {
                return;
            }
            TextTransform text = TextTransform.direct(Nodes.unwrap(input), decoding.operation(), false);
            Node root = text == null ? null : text.stableInput();
            if (root == null) {
                return;
            }
            Read read = new Read(decoding, site, root, path);
            Node loop = loops.repeated(site, root);
            if (loop != null && (decoding.decoder() == null || !Nodes.isInside(decoding.decoder(), loop))
                    && decoding.unchanged(loop)) {
                report(read, loop, true);
                return;
            }
            pair(read);
            if (path.size() >= MAX_DEPTH || !(root instanceof Parameter parameter)
                    || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration owner)
                    || !CallFrame.fixed(owner) || owner.isSynchronized() || owner.getParameters().size() != 1
                    || owner.getBody().orElseThrow().getStatements().size() != 1
                    || !(owner.getBody().get().getStatement(0) instanceof ReturnStmt result)
                    || result.getExpression().map(Nodes::unwrap).orElse(null) != site
                    || decoding.decoder() != null && Nodes.isInside(decoding.decoder(), owner)) {
                return;
            }
            List<MethodCallExpr> nested = new ArrayList<>(path);
            nested.addFirst(site);
            for (CallGraph.Call entry : incoming.uniqueCallsTo(owner)) {
                MethodCallExpr call = entry.site();
                if (remaining <= 0) {
                    break;
                }
                if (call.getArguments().size() == 1 && (owner.isStatic() || call.getScope().isEmpty()
                        || call.getScope().get().isThisExpr())) {
                    visit(decoding, call, call.getArgument(0), nested);
                }
            }
        }

        public void pair(Read read) {
            BlockStmt block = read.straightLine();
            if (block == null) {
                return;
            }
            List<Read> others = previous.computeIfAbsent(read.input(), ignored -> new ArrayList<>());
            for (Read first : others) {
                if (first.site() != read.site() && first.decoding().same(read.decoding())
                        && first.straightLine() == block && read.decoding().unchanged(block)) {
                    boolean ordered = first.site().getBegin().orElseThrow().isBefore(read.site().getBegin().orElseThrow());
                    report(ordered ? read : first, ordered ? first.site() : read.site(), false);
                    return;
                }
            }
            others.add(read);
        }

        public void report(Read read, Node source, boolean loop) {
            SourceFile file = files.get(read.site().findCompilationUnit().orElseThrow());
            List<FindingEvidence.Origin> path = new ArrayList<>();
            path.add(FindingEvidence.Origin.at(file.path(), source));
            List<Violation.Step> steps = new ArrayList<>();
            if (explainPaths()) {
                steps.add(new Violation.Step(file.path(), path.getFirst().line(), loop ? "Обход данных" : "Первый разбор", 0));
            }
            for (MethodCallExpr call : read.path()) {
                SourceFile helper = files.get(call.findCompilationUnit().orElseThrow());
                FindingEvidence.Origin location = FindingEvidence.Origin.at(helper.path(), call);
                path.add(location);
                if (explainPaths()) {
                    steps.add(new Violation.Step(helper.path(), location.line(), "Декодирование в вызываемом методе", 0));
                }
            }
            FindingEvidence.Kind basis = read.path().isEmpty() ? FindingEvidence.Kind.INDIVIDUAL
                    : FindingEvidence.Kind.CALL_CHAIN;
            String context = loop ? " при обходе данных" : " в пределах одного блока";
            Violation finding = violation(file, read.site().getName(), read.decoding().operation()
                    + " повторно разбирает ту же строку" + context
                    + ". Сохраните результат первого разбора, если он доступен только для чтения."
                    + " Проверьте конфигурацию декодера и обработку исключений.");
            findings.add(finding.withEvidence(FindingEvidence.at(read.site().getName(), basis, path))
                    .withConfidence(read.decoding().decoder() == null ? Confidence.PROBABLE : Confidence.SUSPICION)
                    .withSteps(steps));
        }
    }
}
