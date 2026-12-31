package ru.akvine.zond.rules.support.javaapi;

import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Однократная индексация доступных методов платформы, без удержания исходников в кеше. */
public final class JdkMembers {
    private static final ClassValue<JdkMembers> CACHE = new ClassValue<>() {
        @Override
        public JdkMembers computeValue(Class<?> type) {
            try {
                return new JdkMembers(type);
            } catch (LinkageError | SecurityException | TypeNotPresentException unavailable) {
                return new JdkMembers(null);
            }
        }
    };
    public static final String CONSTRUCTOR = "<init>";
    private final Map<String, List<Signature>> overloads = new HashMap<>();
    private final Map<String, Field> fields = new HashMap<>();
    private final boolean available;
    private final int functionArity;

    private JdkMembers(Class<?> type) {
        available = type != null;
        if (type == null) {
            functionArity = -1;
            return;
        }
        for (Method method : type.getMethods()) {
            Method contract = visibleDeclaration(method);
            if (contract != null) {
                add(overloads, contract.getName(), contract);
            }
        }
        functionArity = type.isInterface() ? functionalArity(overloads) : -1;
        if (type.isInterface()) {
            for (Method method : Object.class.getMethods()) {
                if (!overloads.containsKey(method.getName()) || Modifier.isFinal(method.getModifiers())) {
                    add(overloads, method.getName(), method);
                }
            }
        }
        for (Executable constructor : type.getConstructors()) {
            add(overloads, CONSTRUCTOR, constructor);
        }
        for (Field field : type.getFields()) {
            fields.putIfAbsent(field.getName(), field);
        }
        overloads.replaceAll((name, methods) -> List.copyOf(methods));
    }

    /**
     * Публичный наследник непубличного класса иногда содержит только синтетический метод-доступ.
     * Например, StringBuilder.length делегирует реализацию родителю. Мост после стирания generic-типа
     * вроде String.compareTo(Object) не должен расширять исходный контракт.
     */
    public static Method visibleDeclaration(Method method) {
        if (!method.isSynthetic() && !method.isBridge()) {
            return method;
        }
        for (Class<?> parent = method.getDeclaringClass().getSuperclass(); parent != null; parent = parent.getSuperclass()) {
            if (Modifier.isPublic(parent.getModifiers())) {
                break;
            }
            try {
                Method inherited = parent.getDeclaredMethod(method.getName(), method.getParameterTypes());
                if (Modifier.isPublic(inherited.getModifiers()) && !inherited.isSynthetic() && !inherited.isBridge()) {
                    return inherited;
                }
            } catch (NoSuchMethodException absent) {
                // Объявление может быть выше по иерархии.
            }
        }
        return null;
    }

    public static int functionalArity(Map<String, List<Signature>> methods) {
        Signature function = null;
        for (List<Signature> group : methods.values()) {
            for (Signature signature : group) {
                if (!Modifier.isAbstract(signature.executable().getModifiers()) || objectMethod(signature)) {
                    continue;
                }
                if (function != null && (!function.executable().getName().equals(signature.executable().getName())
                        || !function.parameters().equals(signature.parameters()))) {
                    return -1;
                }
                function = signature;
            }
        }
        return function == null ? -1 : function.parameters().size();
    }

    public static boolean objectMethod(Signature method) {
        return switch (method.executable().getName()) {
            case "equals" -> method.parameters().equals(List.of(Object.class));
            case "hashCode", "toString" -> method.parameters().isEmpty();
            default -> false;
        };
    }

    public int functionArity() {
        return functionArity;
    }

    public static JdkMembers of(Class<?> type) {
        return CACHE.get(type);
    }

    public static void add(Map<String, List<Signature>> index, String name, Executable member) {
        List<Signature> group = index.computeIfAbsent(name, ignored -> new ArrayList<>());
        Signature incoming = new Signature(member, List.of(member.getParameterTypes()),
                List.of(member.getGenericParameterTypes()));
        for (int i = 0; i < group.size(); i++) {
            Signature present = group.get(i);
            if (present.parameters().equals(incoming.parameters())) {
                // Возвращаемый тип не создаёт ещё одну перегрузку. Сохраняем наиболее узкое объявление.
                if (present.executable().getDeclaringClass().isAssignableFrom(member.getDeclaringClass())) {
                    group.set(i, incoming);
                }
                return;
            }
        }
        group.add(incoming);
    }

    public boolean available() {
        return available;
    }

    public List<Signature> methods(String name) {
        return overloads.getOrDefault(name, List.of());
    }

    public Field field(String name) {
        return fields.get(name);
    }

    public record Signature(Executable executable, List<Class<?>> parameters, List<Type> generic) {
        public boolean acceptsCount(int count) {
            return executable.isVarArgs() ? count >= parameters.size() - 1 : count == parameters.size();
        }

        public boolean isStatic() {
            return Modifier.isStatic(executable.getModifiers());
        }

        public JdkType parameter(JdkType receiver, int index, boolean spread) {
            int position = spread ? Math.min(parameters.size() - 1, index) : index;
            JdkType type = null;
            if (!receiver.arguments().isEmpty() && generic.size() == parameters.size()) {
                type = receiver.resolve(generic.get(position));
            }
            if (type == null) {
                type = JdkType.of(parameters.get(position));
            }
            return spread && index >= parameters.size() - 1 ? type.component() : type;
        }

        public JdkType result(JdkType receiver, List<JdkType> values) {
            if (!(executable instanceof Method method)) {
                return receiver;
            }
            if (receiver.erased() && !isStatic() && method.getDeclaringClass().getTypeParameters().length > 0
                    || uncheckedInference(method, values)) {
                return JdkType.erasedUse(method.getReturnType());
            }
            return receiver.resolve(method.getGenericReturnType());
        }

        public boolean uncheckedInference(Method method, List<JdkType> values) {
            if (method.getTypeParameters().length == 0 || values.size() != generic.size()) {
                return false;
            }
            for (int i = 0; i < generic.size(); i++) {
                if (values.get(i) == null || !values.get(i).erased()
                        || !(generic.get(i) instanceof ParameterizedType formal)) {
                    continue;
                }
                for (Type argument : formal.getActualTypeArguments()) {
                    // Сырой аргумент подходит к List<?> без предупреждения. Для List<? extends T>,
                    // в том числе с вложенным типом, unchecked conversion стирает и результат.
                    if (!(argument instanceof WildcardType wildcard) || wildcard.getLowerBounds().length > 0
                            || wildcard.getUpperBounds().length != 1 || wildcard.getUpperBounds()[0] != Object.class) {
                        return true;
                    }
                }
            }
            return false;
        }
    }
}
