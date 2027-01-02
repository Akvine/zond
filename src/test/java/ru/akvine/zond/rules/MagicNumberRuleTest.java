package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.codesmell.MagicNumberRule;

import static org.assertj.core.api.Assertions.assertThat;

class MagicNumberRuleTest {
    private final MagicNumberRule rule = new MagicNumberRule();

    @Test
    public void findsUnnamedNumbersInExpressions() {
        assertThat(RuleTests.lines(rule, """
                class Sample {
                    private static final int LIMIT = 100;
                    private int size = 16;
                    @Size(max = 255)
                    private String name;
                    int run(int value) {
                        int timeout = 5000;
                        if (value > 42) {
                            return value * 37;
                        }
                        wait(1500L);
                        double rate = value * 0.15;
                        return value + 1 - 0 * 2;
                    }
                    public int hashCode() {
                        return 31 * size;
                    }
                }
                """)).containsExactly(8, 9, 11, 12);
    }

    @Test
    public void ignoresAnnotationDefaultsRadixAndShiftDistance() {
        assertThat(RuleTests.lines(rule, """
                @interface RateLimiter {
                    int time() default 60;
                }
                class Codec {
                    int decode(String hex, long bits, byte b3, BigInteger big) {
                        int value = Integer.parseInt(hex, 16) + Character.digit(hex.charAt(0), 16);
                        String text = big.toString(36) + new BigInteger(hex, 2);
                        long high = bits >> 16;
                        byte low = (byte) (b3 >>> 6 ^ 0xfc);
                        return Integer.valueOf(16) + value;
                    }
                }
                """)).containsExactly(10);
    }

    @Test
    public void ignoresTestClasses() {
        assertThat(RuleTests.lines(rule, """
                class SampleTest {
                    @Test
                    void works() {
                        assertEquals(42, compute(17));
                    }
                }
                """)).isEmpty();
    }


    @Test
    public void distinguishesCharacterCodesFromArbitraryBusinessNumbers() {
        String source = """
                class Decoder {
                    public int digit(char input) {
                        switch (input) {
                            case '@': return 101;
                            case '$': return 102;
                            case '#': return 103;
                            case '&': return 104;
                            default: return 500;
                        }
                    }
                    public int extended(char input) {
                        return switch (input) {
                            case 'A' -> 17;
                            case 'B' -> 18;
                            case 'C' -> 19;
                            case 'D' -> 20;
                            default -> throw new IllegalArgumentException();
                        };
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(8);
        assertThat(RuleTests.lines(rule, source.replace("return 103", "return 207")))
                .containsExactly(4, 5, 6, 7, 8);
        assertThat(RuleTests.lines(rule, source.replace("case 'C' -> 19", "case 'C' -> retry(19)")))
                .containsExactly(8, 13, 14, 15, 16);
    }
}
