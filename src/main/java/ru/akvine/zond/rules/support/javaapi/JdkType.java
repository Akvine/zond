package ru.akvine.zond.rules.support.javaapi;

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.ArrayList;
import java.util.List;

import ru.akvine.zond.rules.support.StandardOverloads;

/**
 * Тип выражения со стандартным классом и известными аргументами. Для неизвестного типа
 * возвращаем null, для литерала null сохраняем отдельное значение.
 */
public record JdkType(Class<?> raw, List<JdkType> arguments, boolean erased) {
    public static final JdkType NULL_LITERAL = new JdkType(null, List.of());
    private static final int MAX_NESTING = 12;

    public JdkType(Class<?> raw, List<JdkType> arguments) {
        this(raw, arguments, false);
    }

    public JdkType {
        arguments = List.copyOf(arguments);
    }

    public static JdkType of(Class<?> raw) {
        return raw == null ? null : new JdkType(raw, List.of());
    }

    /** Только явно использованный raw type. У List<?> и new ArrayList<>() другие правила вывода типа. */
    public static JdkType erasedUse(Class<?> type) {
        return new JdkType(type, List.of(), type.getTypeParameters().length > 0);
    }

    public boolean isNull() {
        return raw == null;
    }

    public JdkType array(int dimensions) {
        if (dimensions == 0) {
            return this;
        }
        if (raw == null || raw == void.class || dimensions < 0 || dimensions > 32) {
            return null;
        }
        return new JdkType(StandardOverloads.asArray(raw, dimensions), arguments, erased);
    }

    public JdkType component() {
        return raw != null && raw.isArray() ? new JdkType(raw.componentType(), arguments, erased) : null;
    }

    /** Подставляет E из List<E> или K и V из Map<K,V>. Параметры самого метода не выдумываем. */
    public JdkType resolve(Type type) {
        return resolve(type, 0);
    }

    public JdkType resolve(Type type, int depth) {
        if (depth >= MAX_NESTING) {
            return null;
        }
        if (type instanceof Class<?> value) {
            return of(value);
        }
        if (type instanceof GenericArrayType array) {
            JdkType element = resolve(array.getGenericComponentType(), depth + 1);
            return element == null ? null : element.array(1);
        }
        if (type instanceof ParameterizedType named && named.getRawType() instanceof Class<?> owner) {
            List<JdkType> values = new ArrayList<>();
            for (Type argument : named.getActualTypeArguments()) {
                JdkType value = resolve(argument, depth + 1);
                if (value == null) {
                    return of(owner);
                }
                values.add(value);
            }
            return new JdkType(owner, values);
        }
        if (type instanceof TypeVariable<?> parameter && parameter.getGenericDeclaration() instanceof Class<?> owner) {
            JdkType view = as(owner, depth + 1);
            if (view == null || view.arguments.isEmpty()) {
                return null;
            }
            TypeVariable<?>[] parameters = owner.getTypeParameters();
            for (int i = 0; i < parameters.length && i < view.arguments.size(); i++) {
                if (parameter.equals(parameters[i])) {
                    return view.arguments.get(i);
                }
            }
        }
        return null;
    }

    /** Например, ArrayList<String> как Collection<String>. */
    public JdkType as(Class<?> target, int depth) {
        if (raw == target) {
            return this;
        }
        if (raw == null || depth >= MAX_NESTING || !target.isAssignableFrom(raw)) {
            return null;
        }
        if (raw.getSuperclass() != null && target.isAssignableFrom(raw.getSuperclass())) {
            JdkType parent = resolve(raw.getGenericSuperclass(), depth + 1);
            if (parent != null) {
                return parent.as(target, depth + 1);
            }
        }
        Class<?>[] interfaces = raw.getInterfaces();
        for (int i = 0; i < interfaces.length; i++) {
            if (target.isAssignableFrom(interfaces[i])) {
                JdkType parent = resolve(raw.getGenericInterfaces()[i], depth + 1);
                if (parent != null) {
                    return parent.as(target, depth + 1);
                }
            }
        }
        return null;
    }

    public String display() {
        if (raw == null) {
            return "null";
        }
        if (arguments.isEmpty()) {
            return raw.getSimpleName();
        }
        return raw.getSimpleName() + "<" + String.join(", ", arguments.stream().map(JdkType::display).toList()) + ">";
    }
}
