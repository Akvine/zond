package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.enums.Confidence;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Число обращений к внешнему сервису определяется местом применения функции, а не её объявления. */
public final class CallbackLoops {
    private static final Set<String> SPECIAL = Set.of("sort", "parallelSort", "sorted", "min", "max", "collect", "generate");
    private final Map<Expression, Optional<DataTraversal>> executions = new IdentityHashMap<>();
    private final Map<Node, IterationUse> counts = new IdentityHashMap<>();
    private final int targetJava;

    public CallbackLoops(int targetJava) {
        this.targetJava = targetJava;
    }

    public Optional<MethodCallExpr> operation(MethodReferenceExpr reference) {
        Optional<MethodCallExpr> direct = MethodReferences.perElementOperation(reference);
        if (direct.isPresent()) {
            return direct;
        }
        return traversal(reference).map(DataTraversal::operation);
    }

    public boolean overData(MethodCallExpr call, Predicate<Node> ordinary) {
        return overData((Expression) call, ordinary);
    }

    public boolean overData(Expression call, Predicate<Node> ordinary) {
        Expression function = enclosingFunction(call);
        if (function == null || !special(function)) {
            return ordinary.test(call);
        }
        return traversal(function).isPresent();
    }

    public boolean mayRepeat(Node site) {
        return !ConstantValues.isUnreachable(site, null)
                && StreamDemand.mayRepeat(site, targetJava) && count(site) != IterationUse.ONCE;
    }

    public IterationUse count(Node site) {
        return counts.computeIfAbsent(site, IterationUse::of);
    }

    public Confidence confidence(Node site, Confidence usual) {
        return count(site).conditional() ? Confidence.SUSPICION : usual;
    }

    public static Expression enclosingFunction(Node node) {
        if (node instanceof MethodReferenceExpr reference) {
            return reference;
        }
        for (Node scope = node.getParentNode().orElse(null); scope != null && !(scope instanceof BodyDeclaration<?>);
             scope = scope.getParentNode().orElse(null)) {
            if (scope instanceof LambdaExpr lambda) {
                return lambda;
            }
            if (Nodes.isLoop(scope)) {
                break;
            }
        }
        return null;
    }

    public static boolean special(Expression function) {
        Node parent = function.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call) {
            return SPECIAL.contains(call.getNameAsString()) || DataCallbacks.collector(call)
                    || DataCallbacks.adapter(call, function);
        }
        return parent instanceof VariableDeclarator || parent instanceof EnclosedExpr || parent instanceof CastExpr;
    }

    public Optional<DataTraversal> traversal(Expression function) {
        return executions.computeIfAbsent(function, key -> DataCallbacks.executions(key, targetJava).stream()
                .filter(this::repeated).findFirst());
    }

    public boolean repeated(DataTraversal traversal) {
        MethodCallExpr operation = traversal.operation();
        StreamDemand demand = StreamDemand.at(operation, targetJava);
        if (demand.skipped()) {
            return false;
        }
        if (demand.reason() == StreamDemand.Reason.FIRST_ELEMENT || IterationBounds.atMostOne(traversal.input())) {
            return CodeContexts.isRepeatedOverData(operation);
        }
        return true;
    }

    public String advice(Node site, String fallback) {
        if (count(site) == IterationUse.EXIT_DEPENDENT) {
            return ". После операции проверяется условие выхода по текущему элементу."
                    + " Если цикл завершится на первом элементе, повторного вызова не будет."
                    + " Проверьте число обращений на данных, для которых обход продолжается.";
        }
        if (count(site) == IterationUse.NULL_DEPENDENT) {
            return ". Повтор зависит от результата предыдущего вызова. Если он вернёт null,"
                    + " значение может остаться незаполненным до следующей итерации. Проверьте этот случай.";
        }
        Expression function = enclosingFunction(site);
        if (function != null && function.getParentNode().orElse(null) instanceof MethodCallExpr call) {
            long inputs = PublisherCardinality.inputs(call);
            if (inputs >= 0) {
                return ". На одну подписку Flux в этот обработчик поступает до " + inputs
                        + " элементов. При повторной подписке запросы могут выполниться снова.";
            }
        }
        if (function == null || !special(function)) {
            return fallback;
        }
        DataTraversal traversal = traversal(function).orElse(null);
        if (traversal == null) {
            return fallback;
        }
        return switch (traversal.kind()) {
            case SORT -> ". Сортировка может запрашивать ключ одной записи многократно, вплоть до O(N log N) вызовов"
                    + " на весь набор. Если результат стабилен, загрузите ключи пакетом до сортировки.";
            case EXTREMUM -> ". Сравнение при выборе минимума или максимума может запрашивать ключ одной записи"
                    + " многократно. Рассчитайте ключи перед выбором результата.";
            case COLLECT -> ". Функция коллектора может выполнять запрос для каждой записи."
                    + " Проверьте возможность загрузить значения пакетом до группировки.";
            default -> fallback;
        };
    }
}
