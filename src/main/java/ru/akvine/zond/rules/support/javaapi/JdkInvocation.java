package ru.akvine.zond.rules.support.javaapi;

import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StandardOverloads;
import ru.akvine.zond.rules.support.javaapi.JdkMembers.Signature;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.TypeVariable;
import java.util.ArrayList;
import java.util.List;

/** Выбирает фазу вызова до проверки неоднозначности. Неизвестный аргумент может подходить нескольким перегрузкам. */
public final class JdkInvocation {
    public enum Failure {
        UNKNOWN_METHOD, INSTANCE_REQUIRED, ARGUMENTS, AMBIGUOUS, CONSTRUCTION
    }

    public record Selection(JdkType result, Failure failure, List<Signature> possible) {
        public static final Selection UNKNOWN = new Selection(null, null, List.of());

        public static Selection invalid(Failure reason) {
            return new Selection(null, reason, List.of());
        }
    }

    private static final int MAX_ARGUMENTS = 128;
    private static final int MAX_CANDIDATES = 96;
    private static final int REJECT = 3;

    private JdkInvocation() {
    }

    public static Selection select(JdkType owner, String name, boolean typeAccess, List<Expression> arguments,
                                   List<JdkType> values) {
        Class<?> raw = owner.raw();
        boolean construct = name.equals(JdkMembers.CONSTRUCTOR);
        if (raw == null || raw == void.class || raw == MethodHandle.class || raw == VarHandle.class
                || arguments.size() > MAX_ARGUMENTS) {
            return Selection.UNKNOWN;
        }
        if (raw.isArray() && "clone".equals(name) && arguments.isEmpty()) {
            return new Selection(owner, null, List.of());
        }
        if (construct && (raw.isInterface() || Modifier.isAbstract(raw.getModifiers()) || raw.isEnum())) {
            return Selection.invalid(Failure.CONSTRUCTION);
        }
        JdkMembers members = JdkMembers.of(raw);
        List<Signature> signatures = members.methods(name);
        if (!members.available() || signatures.size() > MAX_CANDIDATES) {
            return Selection.UNKNOWN;
        }
        if (signatures.isEmpty()) {
            return Selection.invalid(construct ? Failure.CONSTRUCTION : Failure.UNKNOWN_METHOD);
        }
        int phase = REJECT;
        List<Signature> applicable = new ArrayList<>(2);
        boolean unknown = values.stream().anyMatch(java.util.Objects::isNull);
        for (Signature signature : signatures) {
            if (!signature.acceptsCount(values.size())) {
                continue;
            }
            int current = phase(owner, signature, arguments, values);
            if (current == REJECT || !unknown && current > phase) {
                continue;
            }
            if (!unknown && current < phase) {
                applicable.clear();
            }
            phase = Math.min(phase, current);
            applicable.add(signature);
        }
        if (applicable.isEmpty() && owner.erased() && !typeAccess && !construct) {
            return erasedCall(owner, name, arguments, values);
        }
        if (applicable.isEmpty()) {
            return Selection.invalid(Failure.ARGUMENTS);
        }
        if (typeAccess && !construct && applicable.stream().noneMatch(Signature::isStatic)) {
            return Selection.invalid(Failure.INSTANCE_REQUIRED);
        }
        if (!unknown && applicable.size() > 1) {
            Signature best = mostSpecific(applicable, values.size(), phase == 2);
            if (best != null) {
                applicable.clear();
                applicable.add(best);
            } else if (definiteAmbiguity(applicable)) {
                return Selection.invalid(Failure.AMBIGUOUS);
            }
        }
        JdkType result = applicable.getFirst().result(owner, values);
        for (int i = 1; i < applicable.size() && result != null; i++) {
            if (!result.equals(applicable.get(i).result(owner, values))) {
                result = null;
            }
        }
        return new Selection(result, null, List.copyOf(applicable));
    }

    /** У сырого EnumMap вызов put(Object, Object) разрешается по стёртому контракту Map. */
    public static Selection erasedCall(JdkType owner, String name, List<Expression> arguments, List<JdkType> values) {
        for (Method method : owner.raw().getMethods()) {
            if (method.isBridge() && name.equals(method.getName()) && method.getParameterCount() == values.size()
                    && inheritedClassMethod(method)) {
                Signature bridge = new Signature(method, List.of(method.getParameterTypes()), List.of());
                if (phase(owner, bridge, arguments, values) != REJECT) {
                    return new Selection(JdkType.erasedUse(method.getReturnType()), null, List.of(bridge));
                }
            }
        }
        return Selection.invalid(Failure.ARGUMENTS);
    }

    /** Мост к методу интерфейса сам по себе не создаёт вызываемую перегрузку в исходном коде. */
    public static boolean inheritedClassMethod(Method bridge) {
        for (Class<?> base = bridge.getDeclaringClass().getSuperclass(); base != null; base = base.getSuperclass()) {
            try {
                Method inherited = base.getDeclaredMethod(bridge.getName(), bridge.getParameterTypes());
                if (Modifier.isPublic(inherited.getModifiers()) && !inherited.isSynthetic() && !inherited.isBridge()) {
                    return true;
                }
            } catch (NoSuchMethodException absent) {
                // Проверяем следующее объявление в цепочке базовых классов.
            }
        }
        return false;
    }

    /** 0 — расширение, 1 — упаковка или распаковка, 2 — переменное число аргументов. */
    public static int phase(JdkType owner, Signature signature, List<Expression> arguments, List<JdkType> values) {
        boolean spread = signature.executable().isVarArgs();
        if (values.size() == signature.parameters().size()) {
            int fixed = applicability(owner, signature, arguments, values, false);
            if (fixed < REJECT) {
                return fixed;
            }
        }
        return spread ? applicability(owner, signature, arguments, values, true) : REJECT;
    }

    public static int applicability(JdkType owner, Signature signature, List<Expression> arguments,
                                    List<JdkType> values, boolean spread) {
        int phase = spread ? 2 : 0;
        for (int index = 0; index < values.size(); index++) {
            JdkType value = values.get(index);
            JdkType parameter = signature.parameter(owner, index, spread);
            if (parameter == null) {
                continue;
            }
            if (value == null) {
                Expression input = Nodes.unwrap(arguments.get(index));
                if ((input.isLambdaExpr() || input.isMethodReferenceExpr())
                        && !functionalTarget(signature, index, parameter, input)) {
                    return REJECT;
                }
            } else if (!JavaConversions.argument(value, parameter)) {
                return REJECT;
            } else if (!spread && !value.isNull() && value.raw().isPrimitive() != parameter.raw().isPrimitive()) {
                phase = 1;
            }
        }
        return phase;
    }

    public static boolean functionalTarget(Signature signature, int position, JdkType parameter, Expression input) {
        if (parameter.raw().isInterface()) {
            JdkMembers members = JdkMembers.of(parameter.raw());
            int arity = members.functionArity();
            return !members.available() || arity >= 0
                    && (!input.isLambdaExpr() || arity == input.asLambdaExpr().getParameters().size());
        }
        int index = Math.min(position, signature.generic().size() - 1);
        return index >= 0 && (signature.generic().get(index) instanceof TypeVariable<?>
                || parameter.raw() == Object.class && signature.executable().isVarArgs()
                && signature.executable().getTypeParameters().length > 0);
    }

    public static Signature mostSpecific(List<Signature> candidates, int count, boolean spread) {
        for (Signature candidate : candidates) {
            if (candidates.stream().allMatch(other -> candidate == other || narrower(candidate, other, count, spread))) {
                return candidate;
            }
        }
        return null;
    }

    public static Class<?> parameter(Signature signature, int index, boolean spread) {
        int last = signature.parameters().size() - 1;
        if (spread && index >= last) {
            return signature.parameters().get(last).componentType();
        }
        return signature.parameters().get(index);
    }

    public static boolean narrower(Signature first, Signature second, int count, boolean spread) {
        boolean different = false;
        for (int i = 0; i < count + (spread ? 1 : 0); i++) {
            Class<?> from = parameter(first, i, spread);
            Class<?> to = parameter(second, i, spread);
            if (!StandardOverloads.widens(from, to)) {
                return false;
            }
            different |= from != to;
        }
        return different;
    }

    public static boolean definiteAmbiguity(List<Signature> candidates) {
        if (candidates.stream().anyMatch(overload -> overload.executable().getTypeParameters().length > 0
                || overload.generic().stream().anyMatch(type -> !(type instanceof Class<?>)))) {
            return false;
        }
        return candidates.stream().map(Signature::parameters).distinct().count() == candidates.size();
    }
}
