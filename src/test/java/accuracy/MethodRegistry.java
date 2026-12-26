package accuracy;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class MethodRegistry {
    private static final Map<String, Method> FUNCTIONS = Collections.unmodifiableMap(
            Arrays.stream(Operations.class.getDeclaredMethods())
                    .filter(method -> Modifier.isPublic(method.getModifiers()))
                    .filter(method -> Modifier.isStatic(method.getModifiers()))
                    .collect(Collectors.toMap(Method::getName, Function.identity(), (first, second) -> first, TreeMap::new)));

    public static int apply(String name, int argument) throws ReflectiveOperationException {
        return (int) FUNCTIONS.get(name).invoke(null, argument);
    }

    public static final class Operations {
        public static int twice(int value) {
            return sum(value, value);
        }

        public static int negate(int value) {
            return -value;
        }

        public int instanceOnly(int value) {
            return value;
        }

        protected static int internal(int value) {
            return value;
        }

        private static int sum(int left, int right) {
            return left + right;
        }
    }
}
