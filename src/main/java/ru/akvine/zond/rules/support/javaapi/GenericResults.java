package ru.akvine.zond.rules.support.javaapi;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.javaapi.JdkMembers.Signature;

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Передаёт ограничения целевого типа аргументам обобщённого метода.
 * В List<Number> numbers = List.of(1) тип E определяется также и левой частью присваивания.
 */
public final class GenericResults {
    private static final int MAX_DEPTH = 10;

    public record Conflict(Expression site, JdkType actual, JdkType expected) {}

    private GenericResults() {
    }

    /** Проверяет границы wildcard для входных параметров, включая вложенные фабрики. */
    public static boolean conflictingArguments(JdkType receiver, Signature signature, List<Expression> arguments,
                                               List<JdkType> values, JdkExpressions types) {
        if (receiver.arguments().isEmpty() || signature.executable().isVarArgs()
                || signature.generic().size() != arguments.size()) {
            return false;
        }
        for (int i = 0; i < arguments.size(); i++) {
            JdkType value = values.get(i);
            if (value == null || value.isNull() || !(signature.generic().get(i) instanceof ParameterizedType formal)
                    || !(formal.getRawType() instanceof Class<?> contract)) {
                continue;
            }
            JdkType view = value.as(contract, 0);
            if (view == null) {
                continue;
            }
            Type[] constraints = formal.getActualTypeArguments();
            List<JdkType> limits = new ArrayList<>();
            for (int index = 0; index < constraints.length; index++) {
                Bound bound = bound(receiver, constraints[index]);
                if (bound == null) {
                    continue;
                }
                if (view.arguments().size() == constraints.length && !bound.accepts(view.arguments().get(index))) {
                    return true;
                }
                if (!bound.lower()) {
                    limits.add(bound.type());
                }
            }
            if (!limits.isEmpty() && limits.size() == constraints.length
                    && types.genericConflict(arguments.get(i), new JdkType(contract, limits)) != null) {
                return true;
            }
        }
        return false;
    }

    /** Consumer<? super Number> разрешает Consumer<Object>, но не Consumer<Integer>. */
    public record Bound(JdkType type, boolean lower) {
        public boolean accepts(JdkType supplied) {
            return lower ? JavaConversions.argument(type, supplied) : JavaConversions.argument(supplied, type);
        }
    }

    public static Bound bound(JdkType receiver, Type declared) {
        Type constraint = declared;
        boolean lower = false;
        if (declared instanceof WildcardType wildcard) {
            lower = wildcard.getLowerBounds().length > 0;
            Type[] limits = lower ? wildcard.getLowerBounds() : wildcard.getUpperBounds();
            if (limits.length != 1) {
                return null;
            }
            constraint = limits[0];
        }
        JdkType type = receiver.resolve(constraint);
        return type == null ? null : new Bound(type, lower);
    }

    public static Conflict check(MethodCallExpr call, Signature selected, JdkType expected, JdkExpressions types) {
        if (selected == null || !(selected.executable() instanceof Method method)
                || expected.raw().isPrimitive() || call.getTypeArguments().isPresent()) {
            return null;
        }
        Map<TypeVariable<?>, JdkType> bindings = bind(method.getGenericReturnType(), expected, 0);
        if (bindings.isEmpty()) {
            return null;
        }
        int last = selected.generic().size() - 1;
        for (int i = 0; i < call.getArguments().size() && last >= 0; i++) {
            Expression input = call.getArgument(i);
            JdkType argument = types.value(input);
            if (argument == null || argument.isNull()) {
                continue;
            }
            Type formal = selected.generic().get(Math.min(i, last));
            if (method.isVarArgs() && i >= last && formal instanceof GenericArrayType array) {
                if (call.getArguments().size() == last + 1 && argument.raw().isArray()
                        && selected.parameters().get(last).isAssignableFrom(argument.raw())) {
                    argument = argument.component();
                }
                formal = array.getGenericComponentType();
            }
            Conflict conflict = inspect(input, formal, argument, bindings);
            if (conflict != null) {
                return conflict;
            }
        }
        return null;
    }

    public static Conflict inspect(Expression site, Type formal, JdkType argument, Map<TypeVariable<?>, JdkType> bindings) {
        if (formal instanceof TypeVariable<?> parameter) {
            JdkType required = bindings.get(parameter);
            if (required != null && !JavaConversions.argument(argument, required)) {
                return new Conflict(site, argument, required);
            }
        }
        if (formal instanceof ParameterizedType composite && composite.getRawType() instanceof Class<?> type) {
            JdkType view = argument.as(type, 0);
            Type[] elements = composite.getActualTypeArguments();
            if (view == null || view.arguments().size() != elements.length) {
                return null;
            }
            for (int i = 0; i < elements.length; i++) {
                Type constraint = elements[i];
                if (constraint instanceof WildcardType wildcard && wildcard.getUpperBounds().length == 1) {
                    constraint = wildcard.getUpperBounds()[0];
                }
                if (constraint instanceof TypeVariable<?> variable) {
                    JdkType required = bindings.get(variable);
                    JdkType actual = view.arguments().get(i);
                    if (required != null && !JavaConversions.argument(actual, required)) {
                        return new Conflict(site, actual, required);
                    }
                }
            }
        }
        return null;
    }

    public static Map<TypeVariable<?>, JdkType> bind(Type output, JdkType target, int depth) {
        if (depth >= MAX_DEPTH) {
            return Map.of();
        }
        if (output instanceof TypeVariable<?> variable) {
            return Map.of(variable, target);
        }
        if (target.arguments().isEmpty() || !(output instanceof ParameterizedType produced)
                || !(produced.getRawType() instanceof Class<?> raw) || !target.raw().isAssignableFrom(raw)) {
            return Map.of();
        }
        Type[] actual = produced.getActualTypeArguments();
        TypeVariable<?>[] parameters = raw.getTypeParameters();
        if (actual.length != parameters.length) {
            return Map.of();
        }
        Map<TypeVariable<?>, JdkType> inherited = raw == target.raw() ? Map.of() : inherited(raw, target, depth);
        Map<TypeVariable<?>, JdkType> result = new HashMap<>();
        for (int i = 0; i < parameters.length; i++) {
            JdkType required = raw == target.raw() && i < target.arguments().size()
                    ? target.arguments().get(i) : inherited.get(parameters[i]);
            if (required != null && actual[i] instanceof TypeVariable<?> variable) {
                result.put(variable, required);
            }
        }
        return result;
    }

    public static Map<TypeVariable<?>, JdkType> inherited(Class<?> type, JdkType target, int depth) {
        List<Type> parents = new ArrayList<>(List.of(type.getGenericInterfaces()));
        if (type.getGenericSuperclass() != null) {
            parents.add(type.getGenericSuperclass());
        }
        for (Type parent : parents) {
            Map<TypeVariable<?>, JdkType> known = bind(parent, target, depth + 1);
            if (!known.isEmpty()) {
                return known;
            }
        }
        return Map.of();
    }
}
