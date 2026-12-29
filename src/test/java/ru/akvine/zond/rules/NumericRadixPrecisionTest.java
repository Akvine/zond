package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import ru.akvine.zond.rules.exceptions.RadixPattern;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

import java.math.BigInteger;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class NumericRadixPrecisionTest {
    private final UnhandledNumberFormatRule rule = new UnhandledNumberFormatRule();

    public record Parser(String name, int bits, BiFunction<String, Integer, Number> operation) {
        public boolean unsigned() {
            return name.contains("Unsigned");
        }

        public BigInteger maximum() {
            return BigInteger.TWO.pow(bits).subtract(BigInteger.ONE);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    public static Stream<Parser> parsers() {
        return Stream.of(new Parser("Byte.parseByte", 7, Byte::parseByte),
                new Parser("Short.parseShort", 15, Short::parseShort),
                new Parser("Integer.parseInt", 31, Integer::parseInt),
                new Parser("Integer.parseUnsignedInt", 32, Integer::parseUnsignedInt),
                new Parser("Long.parseLong", 63, Long::parseLong),
                new Parser("Long.parseUnsignedLong", 64, Long::parseUnsignedLong));
    }

    @ParameterizedTest
    @MethodSource("parsers")
    public void verifiesSignedAndUnsignedBoundariesInEveryJdkRadix(Parser parser) {
        BigInteger limit = parser.maximum();
        for (int base = 2; base <= Character.MAX_RADIX; base++) {
            int radix = base;
            String top = limit.toString(radix);
            String next = limit.add(BigInteger.ONE).toString(radix);
            assertThatCode(() -> parser.operation().apply(top, radix)).doesNotThrowAnyException();
            assertThatThrownBy(() -> parser.operation().apply(next, radix)).isInstanceOf(NumberFormatException.class);
            assertThat(new RadixPattern(top, radix).fits(limit.toString(), parser.unsigned())).as(top).isTrue();
            assertThat(new RadixPattern(next, radix).fits(limit.toString(), parser.unsigned())).as(next).isFalse();
            if (!parser.unsigned()) {
                assertThatCode(() -> parser.operation().apply("-" + next, radix)).doesNotThrowAnyException();
                assertThat(new RadixPattern("-" + next, radix).fits(limit.toString(), false)).isTrue();
                assertThat(new RadixPattern("-?" + next, radix).fits(limit.toString(), false)).isFalse();
            }
        }
    }

    @ParameterizedTest
    @MethodSource("parsers")
    public void onlyTrustsTheValidatedAlphabetAndWidth(Parser parser) {
        for (int radix : new int[]{2, 3, 8, 10, 16, 24, 36}) {
            String digit = Character.toString(Character.forDigit(radix - 1, radix));
            int width = parser.maximum().toString(radix).length();
            if (new BigInteger(digit.repeat(width), radix).compareTo(parser.maximum()) > 0) {
                width--;
            }
            String alphabet = radix <= 10 ? "[0-" + digit + "]" : "[0-9a-" + digit + "]";
            String sign = parser.unsigned() ? "[+]?" : "[-+]?";
            String pattern = sign + alphabet + "{1,%d}";
            String good = digit.repeat(width);
            String overflow = good + digit;
            assertThatCode(() -> parser.operation().apply(good, radix)).doesNotThrowAnyException();
            assertThatThrownBy(() -> parser.operation().apply(overflow, radix)).isInstanceOf(NumberFormatException.class);
            check(parser, radix, pattern.formatted(width), pattern.formatted(width + 1));
        }
        int digits = parser.bits() / 4;
        String suffix = "[0-9a-fA-F]{" + digits + "}";
        check(parser, 16, suffix, "[0-9a-g]{" + digits + "}");
        check(parser, 16, "^" + suffix + "$", "[0-9a-f]{0," + digits + "}");
        check(parser, 16, (parser.unsigned() ? "0" : "[0-7]") + suffix, (parser.unsigned() ? "[01]" : "[0-8]") + suffix);
        check(parser, 16, "[+]?" + suffix, (parser.unsigned() ? "[+-]?" : "[A-z]") + suffix);
    }

    public void check(Parser parser, int radix, String valid, String invalid) {
        String code = """
                import java.util.regex.Pattern;
                class Reader {
                    private static final Pattern GRAMMAR = Pattern.compile("%1$s");
                    private static boolean valid(String text) { return text != null && text.matches("%1$s"); }
                    public long convert(String input) {
                        if (input.matches("%2$s")) { return %3$s(input, %4$d); }
                        if (GRAMMAR.matcher(input).matches()) { return %3$s(input, %4$d); }
                        if (valid(input)) { return %3$s(input, %4$d); }
                        return 0;
                    }
                }
                """.formatted(valid, invalid, parser.name(), radix);
        assertThat(RuleTests.lines(rule, code)).as(code).containsExactly(6);
    }

    @Test
    public void rejectsPartialMatchesDifferentInputsAndModifiedPatterns() {
        String code = """
                import java.util.regex.Pattern;
                class Reader {
                    public void accept(String text, String other) {
                        if (text.matches("[0-7]{1,3}")) { Integer.parseInt(other, 8); }
                        if (!text.matches("[0-7]{1,3}")) { Integer.parseInt(text, 8); }
                        if (Pattern.compile("[0-7]{1,3}").matcher(text).find()) { Integer.parseInt(text, 8); }
                        if (text.matches("0*[0-7]{1,3}")) { Integer.parseInt(text, 8); }
                        if (other.matches("[0-7]{1,3}")) { other = text; Integer.parseInt(other, 8); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(4, 5, 6, 8);
        assertThat(new RadixPattern("[0-9]{1,999999999}", 10).fits("127", false)).isFalse();
        assertThat(new RadixPattern("(0|1){5}", 2).fits("127", false)).isFalse();
        assertThat(new RadixPattern("[A-z]", 36).fits("127", false)).isFalse();
    }
}
