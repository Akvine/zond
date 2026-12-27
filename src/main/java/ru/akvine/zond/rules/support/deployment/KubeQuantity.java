package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Значение resource.Quantity в базовых единицах. Перевод в long до сравнения потерял бы доли CPU. */
public final class KubeQuantity {
    private static final Pattern QUANTITY = Pattern.compile(
            "([+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+))([numkMGTPE]|[KMGTPE]i|[eE][+-]?\\d+)?");
    private static final Pattern SUFFIX_ONLY = Pattern.compile("[+-]?(?:[numkMGTPE]|[KMGTPE]i)");
    private static final BigDecimal MAX_BINARY = BigDecimal.valueOf(Long.MAX_VALUE);
    private static final int MAX_CHARS = 128;
    private static final int MAX_EXPONENT = 256;

    private KubeQuantity() {
    }

    public static boolean literal(YamlNode node) {
        return node.isScalar() && node.scalarType() != YamlNode.ScalarType.NULL && literal(node.text());
    }

    private static boolean literal(String value) {
        return value.length() <= MAX_CHARS && !value.contains("$") && !value.contains("{{")
                && !value.contains("@") && !value.contains("<<") && !value.contains("%{");
    }

    public static Optional<BigDecimal> parse(String value) {
        if (!literal(value)) {
            return Optional.empty();
        }
        String text = value.strip();
        Matcher match = QUANTITY.matcher(text);
        if (!match.matches()) {
            // В Go пустая целая часть с допустимым суффиксом нормализуется в ноль.
            return SUFFIX_ONLY.matcher(text).matches() ? Optional.of(BigDecimal.ZERO) : Optional.empty();
        }
        String suffix = match.group(2);
        BigDecimal number = new BigDecimal(match.group(1));
        if (suffix != null) {
            if (suffix.endsWith("i")) {
                int bits = ("KMGTPE".indexOf(suffix.charAt(0)) + 1) * 10;
                number = number.multiply(BigDecimal.valueOf(1L << bits)).min(MAX_BINARY);
            } else {
                int exponent = decimalExponent(suffix);
                if (exponent < -MAX_EXPONENT || exponent > MAX_EXPONENT) {
                    return Optional.empty();
                }
                number = number.scaleByPowerOfTen(exponent);
            }
        }
        if (number.scale() > 9) {
            number = number.setScale(9, RoundingMode.UP);
        }
        return Optional.of(number.stripTrailingZeros());
    }

    private static int decimalExponent(String suffix) {
        if (suffix.length() == 1) {
            return ("num kMGTPE".indexOf(suffix) - 3) * 3;
        }
        try {
            return Integer.parseInt(suffix.substring(1));
        } catch (NumberFormatException overflow) {
            return Integer.MAX_VALUE;
        }
    }
}
