package ru.akvine.zond.rules.support.binding;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import org.springframework.boot.convert.ApplicationConversionService;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.SpringBinding;
import ru.akvine.zond.rules.support.binding.BindingMembers.Member;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Optional;
import java.util.Set;

/** Поддерживаем только скалярные стандартные конвертеры. Значения из проекта в сообщения не попадают. */
public final class BoundConstraint {
    private static final Set<String> NUMERIC = Set.of("Min", "Max", "DecimalMin", "DecimalMax",
            "Positive", "PositiveOrZero", "Negative", "NegativeOrZero", "Digits", "Range");

    private BoundConstraint() {
    }

    public static Optional<String> violation(SpringBinding binding, Member member, String raw) {
        if (raw == null || raw.contains("${") || raw.contains("#{") || raw.startsWith("ENC(")
                || raw.startsWith("{cipher}") || raw.length() > 8192) {
            return Optional.empty();
        }
        Class<?> target = standardTarget(LocalTypes.typeName(member.type()));
        if (target == null || member.type().isClassOrInterfaceType()
                && !binding.standardType(member.type().asClassOrInterfaceType(), target)) {
            return Optional.empty();
        }
        Object value;
        try {
            value = target == String.class ? raw : ApplicationConversionService.getSharedInstance().convert(raw, target);
        } catch (IllegalArgumentException | org.springframework.core.convert.ConversionException invalid) {
            // Ошибку преобразования уже показывает проверка схемы.
            return Optional.empty();
        }
        for (AnnotationExpr annotation : member.constraints()) {
            if (Queries.member(annotation, "groups").isPresent()) {
                continue;
            }
            String name = annotation.getName().getIdentifier();
            if (violates(annotation, name, value)) {
                return Optional.of(name);
            }
        }
        return Optional.empty();
    }

    private static Class<?> standardTarget(String name) {
        return switch (name) {
            case "String" -> String.class;
            case "int", "Integer" -> Integer.class;
            case "short", "Short" -> Short.class;
            case "byte", "Byte" -> Byte.class;
            case "long", "Long" -> Long.class;
            case "boolean", "Boolean" -> Boolean.class;
            case "BigInteger" -> BigInteger.class;
            case "BigDecimal" -> BigDecimal.class;
            default -> null;
        };
    }

    private static boolean violates(AnnotationExpr annotation, String name, Object value) {
        if (value == null) {
            return name.equals("NotNull") || name.equals("NotEmpty") || name.equals("NotBlank");
        }
        return switch (name) {
            case "Null" -> true;
            case "AssertTrue" -> Boolean.FALSE.equals(value);
            case "AssertFalse" -> Boolean.TRUE.equals(value);
            case "NotEmpty" -> value instanceof String text && text.isEmpty();
            case "NotBlank" -> value instanceof String text && text.isBlank();
            case "Size", "Length" -> value instanceof String text
                    && outside(annotation, BigDecimal.valueOf(text.length()));
            default -> NUMERIC.contains(name) && !(value instanceof Boolean) && invalidNumber(annotation, name, value);
        };
    }

    private static boolean invalidNumber(AnnotationExpr annotation, String name, Object value) {
        BigDecimal number;
        try {
            number = new BigDecimal(value.toString());
        } catch (NumberFormatException invalid) {
            return true;
        }
        return switch (name) {
            case "Positive" -> number.signum() <= 0;
            case "PositiveOrZero" -> number.signum() < 0;
            case "Negative" -> number.signum() >= 0;
            case "NegativeOrZero" -> number.signum() > 0;
            case "Range" -> outside(annotation, number);
            case "Digits" -> exceeds(annotation, "integer", (long) number.precision() - number.scale())
                    || exceeds(annotation, "fraction", Math.max(0, number.scale()));
            case "Min", "Max", "DecimalMin", "DecimalMax" -> bound(annotation, name, number);
            default -> false;
        };
    }

    private static boolean outside(AnnotationExpr annotation, BigDecimal number) {
        return limit(annotation, "min").filter(min -> number.compareTo(min) < 0).isPresent()
                || limit(annotation, "max").filter(max -> number.compareTo(max) > 0).isPresent();
    }

    private static boolean exceeds(AnnotationExpr annotation, String name, long digits) {
        return limit(annotation, name).filter(bound -> BigDecimal.valueOf(digits).compareTo(bound) > 0).isPresent();
    }

    private static boolean bound(AnnotationExpr annotation, String name, BigDecimal value) {
        boolean exclusive = Queries.member(annotation, "inclusive").flatMap(ConstantValues::condition)
                .filter(enabled -> !enabled).isPresent();
        return limit(annotation, "value").map(limit -> {
            int comparison = value.compareTo(limit);
            return comparison == 0 ? exclusive : name.endsWith("Min") ? comparison < 0 : comparison > 0;
        }).orElse(false);
    }

    private static Optional<BigDecimal> limit(AnnotationExpr annotation, String name) {
        for (Expression argument : AnnotationValues.expressions(annotation, Set.of(name))) {
            Object value = ConstantValues.evaluate(argument).orElse(null);
            if (value instanceof Number || value instanceof String) {
                try {
                    return Optional.of(new BigDecimal(value.toString()));
                } catch (NumberFormatException unknown) {
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }
}
