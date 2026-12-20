package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.MethodStore;

import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** По одному плану на объявление. Значения аргументов различают специализации одного плана. */
public final class IncrementalSummary {
    private static final int MAX_CALL_DEPTH = 24;
    private final MethodStore store;
    private final Function<MethodCallExpr, Optional<MethodDeclaration>> lookup;
    private final Map<MethodDeclaration, PureIntProgram> plans = new IdentityHashMap<>();
    private final Set<MethodDeclaration> visiting = Collections.newSetFromMap(new IdentityHashMap<>());

    public IncrementalSummary(MethodStore store, Function<MethodCallExpr, Optional<MethodDeclaration>> lookup) {
        this.store = store;
        this.lookup = lookup;
    }

    public FlowSummary reuse(MethodDeclaration method) {
        return reuse(method, List.of());
    }

    public FlowSummary reuse(MethodDeclaration method, List<FlowValue> arguments) {
        if (arguments.size() != method.getParameters().size() || !PureIntProgram.fixedTarget(method)) {
            return null;
        }
        int[] values = new int[arguments.size()];
        for (int i = 0; i < arguments.size(); i++) {
            FlowValue value = arguments.get(i);
            if (!value.isConstant() || value.min() < Integer.MIN_VALUE || value.max() > Integer.MAX_VALUE) {
                return null;
            }
            values[i] = (int) value.min();
        }
        PureIntProgram plan = plan(method);
        if (plan == null) {
            return null;
        }
        int result = evaluate(plan, values);
        return new FlowSummary(FlowValue.number(result, result),
                Set.of(), Set.of(), false, false, Map.of(), Set.of(), Map.of(), null);
    }

    private int evaluate(PureIntProgram plan, int[] values) {
        if (store == null || !store.enabled()) {
            return plan.evaluate(values);
        }
        String key = values.length == 0 ? plan.key() : MethodStore.hash(plan.key() + Arrays.toString(values));
        return store.get(key, () -> plan.evaluate(values));
    }

    private PureIntProgram plan(MethodDeclaration method) {
        if (plans.containsKey(method)) {
            return plans.get(method);
        }
        if (visiting.size() >= MAX_CALL_DEPTH || !PureIntProgram.accepts(method) || !visiting.add(method)) {
            return null;
        }
        try {
            PureIntProgram result = new PureIntProgram.Compiler(this::resolve).compile(method);
            plans.put(method, result);
            return result;
        } catch (NumberFormatException invalidLiteral) {
            return null;
        } finally {
            visiting.remove(method);
        }
    }

    private PureIntProgram resolve(MethodCallExpr call) {
        MethodDeclaration target = lookup.apply(call).orElse(null);
        if (target == null || !target.isStatic() && call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
            return null;
        }
        return plan(target);
    }
}
