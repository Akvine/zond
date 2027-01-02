package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.function.Predicate;

/** Нижняя граница после успешно завершённой строгой проверки AssertJ или JUnit. */
public final class SizeAssertions {
    private SizeAssertions() {
    }

    public static boolean atLeast(MethodCallExpr check, long needed, Predicate<Expression> subject,
                                  Predicate<Expression> size) {
        String name = check.getNameAsString();
        if (name.equals("notEmpty") && needed == 1 && !check.getArguments().isEmpty()
                && check.getArguments().size() <= 2 && subject.test(check.getArgument(0))) {
            return LibrarySymbols.contract(check, "org.springframework.util.Assert");
        }
        if (name.equals("assertEquals") && check.getArguments().size() == 2
                && (LibrarySymbols.qualified(check, "org.junit.jupiter.api.Assertions")
                || LibrarySymbols.qualified(check, "org.junit.Assert"))) {
            return equal(check.getArgument(0), check.getArgument(1), needed, size)
                    || equal(check.getArgument(1), check.getArgument(0), needed, size);
        }
        if (name.equals("isNotEmpty") && needed == 1 && check.getArguments().isEmpty()) {
            return AssertedValues.subject(check).filter(subject).isPresent();
        }
        if (check.getArguments().size() != 1) {
            return false;
        }
        return switch (name) {
            case "hasSize", "hasSizeGreaterThanOrEqualTo" -> bound(check, needed, subject);
            case "hasSizeGreaterThan" -> bound(check, needed - 1, subject);
            case "isEqualTo", "isGreaterThanOrEqualTo" -> bound(check, needed, size);
            case "isGreaterThan" -> bound(check, needed - 1, size);
            default -> false;
        };
    }

    private static boolean equal(Expression expected, Expression actual, long needed, Predicate<Expression> size) {
        Long count = ConstantOperations.number(expected);
        return count != null && count >= needed && size.test(Nodes.unwrap(actual));
    }

    private static boolean bound(MethodCallExpr check, long needed, Predicate<Expression> subject) {
        Long count = ConstantOperations.number(check.getArgument(0));
        return count != null && count >= needed && AssertedValues.subject(check).filter(subject).isPresent();
    }
}
