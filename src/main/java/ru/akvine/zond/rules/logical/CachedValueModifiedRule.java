package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheOperations;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Объект, полученный из кеша, меняют на месте. Кеш в памяти хранит ссылку, а не копию: изменение попадает
 * в кеш и достается всем, кто получит объект следующим.
 */
@Component
public class CachedValueModifiedRule extends AbstractContextRule {
    private static final Set<String> MUTATORS = Set.of(
            "add", "addAll", "addFirst", "addLast", "remove", "removeAll", "removeIf", "retainAll", "clear", "sort",
            "put", "putAll", "putIfAbsent", "replaceAll", "set", "push", "pop");
    private static final Pattern SETTER = Pattern.compile("^set[A-Z].*");
    // Collections.sort(list), Collections.reverse(list)
    private static final String COLLECTIONS = "Collections";
    private static final Set<String> COLLECTIONS_MUTATORS = Set.of("sort", "reverse", "shuffle", "swap", "fill", "addAll");

    @Override
    public String code() {
        return RuleCodes.CACHED_VALUE_MODIFIED_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет изменение объекта, полученного из @Cacheable-метода";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        CacheOperations model = CacheOperations.of(new Review(context, this));
        Set<String> names = new HashSet<>();
        for (CacheOperations.Operation op : model.all()) {
            if (shared(op)) {
                names.add(op.method().getNameAsString());
            }
        }
        if (names.isEmpty()) {
            return violations;
        }
        CallGraph graph = CallGraph.of(context.sources());
        for (SourceFile sourceFile : context.sources()) {
            for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
                if (!names.contains(call.getNameAsString())
                        || call.getScope().map(Expression::isThisExpr).orElse(true)) {
                    continue;
                }
                List<MethodDeclaration> targets = graph.targetsOf(call);
                if (targets.size() != 1 || model.of(targets.getFirst()).stream().noneMatch(this::shared)) {
                    continue;
                }
                MethodDeclaration cached = targets.getFirst();
                for (MethodCallExpr change : changesOf(call)) {
                    violations.add(violation(sourceFile, change,
                            "Объект из кеша ('" + cached.getNameAsString() + "' помечен @Cacheable) меняется"
                                    + " вызовом '" + change.getNameAsString() + "': кеш в памяти отдает всем один"
                                    + " и тот же объект, поэтому изменение увидят и остальные, кто получит его"
                                    + " из кеша; работайте с копией либо возвращайте из кешируемого метода"
                                    + " неизменяемый объект"));
                }
            }
        }
        return violations;
    }

    private boolean shared(CacheOperations.Operation op) {
        return op.active() && op.kind().equals(CacheOperations.READ) && op.manager().byReference()
                && !op.customResolver() && !op.conditional();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // service.cached().add(x) либо List<X> list = service.cached(); ... list.add(x)
    private List<MethodCallExpr> changesOf(MethodCallExpr cachedCall) {
        Optional<Node> parent = cachedCall.getParentNode();
        if (parent.filter(node -> node instanceof MethodCallExpr outer
                && outer.getScope().filter(scope -> scope == cachedCall).isPresent()
                && isMutator(outer)).isPresent()) {
            return List.of((MethodCallExpr) parent.get());
        }
        if (parent.isEmpty() || !(parent.get() instanceof VariableDeclarator variable)) {
            return List.of();
        }
        Optional<Node> callable = Nodes.enclosingCallable(cachedCall);
        if (callable.isEmpty()) {
            return List.of();
        }
        Node owner = callable.get();
        List<AssignExpr> assignments = owner.findAll(AssignExpr.class, assignment ->
                LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == variable);
        return owner.findAll(MethodCallExpr.class).stream()
                .filter(call -> Evidence.before(variable, call) && !ConstantValues.isUnreachable(call, owner))
                .filter(call -> changes(call, variable))
                .filter(call -> assignments.stream().noneMatch(update -> Evidence.between(variable, update, call)))
                .toList();
    }

    private boolean changes(MethodCallExpr call, VariableDeclarator variable) {
        if (call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == variable) {
            return isMutator(call);
        }
        return COLLECTIONS_MUTATORS.contains(call.getNameAsString())
                && call.getScope().filter(scope -> scope.toString().equals(COLLECTIONS)).isPresent()
                && !call.getArguments().isEmpty()
                && LocalTypes.aliasRoot(call.getArgument(0)).orElse(null) == variable;
    }

    private boolean isMutator(MethodCallExpr call) {
        return MUTATORS.contains(call.getNameAsString()) && !call.getArguments().isEmpty()
                || "clear".equals(call.getNameAsString())
                || SETTER.matcher(call.getNameAsString()).matches() && call.getArguments().size() == 1;
    }
}
