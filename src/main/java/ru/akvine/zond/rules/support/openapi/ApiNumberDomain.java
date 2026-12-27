package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.parsers.YamlNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Set;

/** Точные границы JSON Schema. Для дискретной области сравниваем первые и последние достижимые числа. */
public record ApiNumberDomain(Bound lower, Bound upper, BigDecimal step) {
    private static final int MAX_LENGTH = 100;
    private static final int MAX_SCALE = 64;

    public record Bound(BigDecimal number, boolean exclusive) {
        public boolean stricterThan(Bound previous, boolean lower) {
            if (previous == null) {
                return true;
            }
            int result = number.compareTo(previous.number);
            if (result == 0) {
                return exclusive && !previous.exclusive;
            }
            return lower ? result > 0 : result < 0;
        }

        public boolean excludes(BigDecimal value, boolean lower) {
            int order = number.compareTo(value);
            if (order == 0) {
                return exclusive;
            }
            return lower ? order > 0 : order < 0;
        }

        public Bound reachable(BigDecimal stride, boolean lower) {
            if (stride == null) {
                return this;
            }
            RoundingMode rounding = lower ? RoundingMode.CEILING : RoundingMode.FLOOR;
            BigDecimal first = number.divide(stride, 0, rounding).multiply(stride);
            if (exclusive && first.compareTo(number) == 0) {
                first = lower ? first.add(stride) : first.subtract(stride);
            }
            return new Bound(first, false);
        }
    }

    /** Неизвестный шаг и слишком длинные числа не заменяем бесконечной областью. */
    public static ApiNumberDomain of(YamlNode schema, boolean integer) {
        BigDecimal step = number(schema.get("multipleOf"));
        if (schema.get("multipleOf").exists() && (step == null || step.signum() <= 0)) {
            return null;
        }
        if (integer) {
            step = integralStep(step);
        }
        for (String key : Set.of("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum")) {
            YamlNode value = schema.get(key);
            if (value.exists() && !(key.startsWith("exclusive") && value.scalarType() == YamlNode.ScalarType.BOOLEAN)
                    && number(value) == null) {
                return null;
            }
        }
        return new ApiNumberDomain(endpoint(schema, true, step), endpoint(schema, false, step), step);
    }

    public boolean empty() {
        return lower != null && upper != null && (lower.excludes(upper.number(), true) || upper.excludes(lower.number(), false));
    }

    public boolean contains(BigDecimal number) {
        if (lower != null && lower.excludes(number, true) || upper != null && upper.excludes(number, false)) {
            return false;
        }
        return step == null || number.remainder(step).signum() == 0;
    }

    public String outside(ApiNumberDomain accepted) {
        if (empty()) {
            return "";
        }
        if (accepted.lower != null && accepted.lower.stricterThan(lower, true)) {
            return "нижняя граница получателя строже";
        }
        if (accepted.upper != null && accepted.upper.stricterThan(upper, false)) {
            return "верхняя граница получателя строже";
        }
        if (accepted.step == null) {
            return "";
        }
        if (single()) {
            return accepted.contains(lower.number()) ? "" : "единственное значение не кратно шагу получателя";
        }
        if (step == null || step.remainder(accepted.step).signum() != 0) {
            return "допустимы числа вне шага получателя " + accepted.step.toPlainString();
        }
        return "";
    }

    /** Считаем размер прогрессии, не разворачивая потенциально огромный диапазон в памяти. */
    public boolean coveredBy(Set<BigDecimal> values) {
        if (empty()) {
            return true;
        }
        if (single()) {
            return values.stream().anyMatch(value -> lower.number().compareTo(value) == 0);
        }
        if (lower == null || upper == null || step == null) {
            return false;
        }
        BigDecimal size = upper.number().subtract(lower.number()).divideToIntegralValue(step).add(BigDecimal.ONE);
        if (size.compareTo(BigDecimal.valueOf(values.size())) > 0) {
            return false;
        }
        return size.compareTo(BigDecimal.valueOf(values.stream().filter(this::contains).count())) == 0;
    }

    public static BigDecimal number(YamlNode node) {
        String value = node.text();
        if (node.scalarType() != YamlNode.ScalarType.NUMBER || value.isBlank() || value.length() > MAX_LENGTH) {
            return null;
        }
        try {
            BigDecimal parsed = new BigDecimal(value);
            if (parsed.scale() < -MAX_SCALE || parsed.scale() > MAX_SCALE) {
                return null;
            }
            return parsed.stripTrailingZeros();
        } catch (NumberFormatException unknown) {
            return null;
        }
    }

    private boolean single() {
        return lower != null && upper != null && lower.number().compareTo(upper.number()) == 0;
    }

    private static BigDecimal integralStep(BigDecimal multiple) {
        if (multiple == null) {
            return BigDecimal.ONE;
        }
        if (multiple.scale() <= 0) {
            return multiple;
        }
        // Для integer с шагом 1.5 достижимы только целые кратные 3.
        BigInteger numerator = multiple.unscaledValue();
        BigInteger divisor = numerator.gcd(BigInteger.TEN.pow(multiple.scale()));
        return new BigDecimal(numerator.divide(divisor));
    }

    private static Bound endpoint(YamlNode schema, boolean lower, BigDecimal step) {
        String key = lower ? "minimum" : "maximum";
        YamlNode exclusive = schema.get(lower ? "exclusiveMinimum" : "exclusiveMaximum");
        BigDecimal value = number(schema.get(key));
        Bound bound = value == null ? null : new Bound(value, exclusive.is("true"));
        BigDecimal strict = number(exclusive);
        if (strict != null) {
            Bound candidate = new Bound(strict, true);
            if (candidate.stricterThan(bound, lower)) {
                bound = candidate;
            }
        }
        return bound == null ? null : bound.reachable(step, lower);
    }
}
