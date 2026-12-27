package ru.akvine.zond.rules.support.metrics;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.Set;

/** Отличаем снимок числа от изменяемого состояния и проверяем, у кого остаётся сильная ссылка на него. */
public final class GaugeState {
    private static final Set<String> BOXED = Set.of("Byte", "Short", "Integer", "Long", "Float", "Double");
    private static final Set<String> PRIMITIVES = Set.of("byte", "short", "int", "long", "float", "double");
    private static final Set<String> ATOMIC = Set.of("AtomicInteger", "AtomicLong", "LongAdder", "DoubleAdder");

    private GaugeState() {
    }

    public static boolean snapshot(Expression state) {
        Expression value = LocalTypes.initialExpression(state);
        if (MetricTypes.number(value) != null) {
            return true;
        }
        String type = LocalTypes.typeOf(state).orElse("");
        if (PRIMITIVES.contains(type) || BOXED.contains(type) && LibraryTypes.isType(state, "java.lang." + type)) {
            return true;
        }
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        if (Evidence.named(call, "valueOf")) {
            return BOXED.stream().anyMatch(name -> LibrarySymbols.on(call, "java.lang." + name));
        }
        if (Evidence.named(call, "size") && call.getArguments().isEmpty()) {
            return true;
        }
        if (Evidence.named(call, "get", "sum", "intValue", "longValue", "doubleValue")) {
            String owner = Evidence.receiverType(call);
            return ATOMIC.contains(owner) && call.getScope().filter(scope ->
                    LibraryTypes.isType(scope, "java.util.concurrent.atomic." + owner)).isPresent();
        }
        return false;
    }

    public static boolean ephemeral(MetricRegistration registration, Expression state) {
        if (registration.strong() || !fresh(LocalTypes.initialExpression(state))) {
            return false;
        }
        MethodCallExpr site = registration.site();
        if (!Evidence.named(site, "register") && !Evidence.discarded(site)) {
            return false;
        }
        if (state.isObjectCreationExpr()) {
            return true;
        }
        VariableDeclarator local = LocalTypes.stableLocal(state).orElse(null);
        MethodDeclaration owner = Evidence.method(state).orElse(null);
        if (local == null || owner == null) {
            return false;
        }
        for (NameExpr use : owner.findAll(NameExpr.class)) {
            if (use == state || !use.getNameAsString().equals(local.getNameAsString())
                    || LocalTypes.findDeclaration(use).orElse(null) != local) {
                continue;
            }
            if (use.getParentNode().orElse(null) instanceof MethodCallExpr call && call.getScope().orElse(null) == use
                    && use.findAncestor(LambdaExpr.class).isEmpty()) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean fresh(Expression value) {
        if (!value.isObjectCreationExpr()) {
            return false;
        }
        String name = value.asObjectCreationExpr().getType().getNameAsString();
        String packageName = ATOMIC.contains(name) ? "java.util.concurrent.atomic." : "java.util.";
        return (ATOMIC.contains(name) || Set.of("ArrayList", "LinkedList", "HashSet", "HashMap").contains(name))
                && LibraryTypes.isType(value.asObjectCreationExpr().getType(), packageName + name);
    }
}
