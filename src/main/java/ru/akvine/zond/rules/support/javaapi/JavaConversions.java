package ru.akvine.zond.rules.support.javaapi;

import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.ConstantEvaluator;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.StandardOverloads;

/** Различия между приведениями при присваивании и передаче аргумента (JLS 5.2, 5.3). */
public final class JavaConversions {
    private JavaConversions() {
    }

    /** Неизвестный тип не даёт оснований отбрасывать перегрузку. */
    public static boolean argument(JdkType value, JdkType target) {
        if (value == null || target == null) {
            return true;
        }
        if (target.isNull() || target.raw() == void.class || value.raw() == void.class) {
            return false;
        }
        if (value.isNull()) {
            return !target.raw().isPrimitive();
        }
        if (StandardOverloads.converts(value.raw(), target.raw())) {
            return true;
        }
        if (!StandardOverloads.widens(value.raw(), target.raw())) {
            return false;
        }
        if (target.arguments().isEmpty()) {
            return true;
        }
        JdkType view = value.as(target.raw(), 0);
        return view == null || compatibleArguments(view, target);
    }

    public static boolean compatibleArguments(JdkType value, JdkType target) {
        if (target.arguments().isEmpty() || value.arguments().size() != target.arguments().size()) {
            return true;
        }
        for (int i = 0; i < value.arguments().size(); i++) {
            JdkType actual = value.arguments().get(i);
            JdkType required = target.arguments().get(i);
            if (actual.raw() != required.raw() || !compatibleArguments(actual, required)) {
                return false;
            }
        }
        return true;
    }

    public static boolean assignment(Expression input, JdkType value, JdkType target) {
        if (argument(value, target)) {
            return true;
        }
        if (value.isNull() || !smallInteger(value.raw())) {
            return false;
        }
        Class<?> narrow = StandardOverloads.primitive(target.raw());
        if (narrow != byte.class && narrow != short.class && narrow != char.class) {
            return false;
        }
        // Сужение константы при присваивании разрешено, если она помещается в целевой тип.
        if (!ConstantEvaluator.compileTimeNumber(input, 0)) {
            return false;
        }
        Object constant = ConstantValues.evaluate(input).orElse(null);
        if (!(constant instanceof Long number)) {
            return true;
        }
        if (narrow == byte.class) {
            return number >= Byte.MIN_VALUE && number <= Byte.MAX_VALUE;
        }
        if (narrow == short.class) {
            return number >= Short.MIN_VALUE && number <= Short.MAX_VALUE;
        }
        return number >= Character.MIN_VALUE && number <= Character.MAX_VALUE;
    }

    public static boolean smallInteger(Class<?> type) {
        return type == byte.class || type == short.class || type == int.class || type == char.class;
    }

    public static Class<?> promote(Class<?> source) {
        Class<?> type = StandardOverloads.primitive(source);
        return smallInteger(type) ? int.class : type;
    }

    public static Class<?> promote(Class<?> left, Class<?> right) {
        Class<?> first = promote(left);
        Class<?> second = promote(right);
        if (first == null || second == null) {
            return null;
        }
        if (first == boolean.class || second == boolean.class) {
            return first == second ? boolean.class : null;
        }
        return StandardOverloads.widens(first, second) ? second : first;
    }
}
