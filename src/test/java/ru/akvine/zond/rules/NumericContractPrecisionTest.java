package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

import static org.assertj.core.api.Assertions.assertThat;

public class NumericContractPrecisionTest {
    private final UnhandledNumberFormatRule rule = new UnhandledNumberFormatRule();

    @ParameterizedTest
    @CsvSource({"Byte.parseByte,Byte.valueOf", "Short.parseShort,Short.valueOf", "Integer.parseInt,Integer.valueOf",
            "Integer.parseUnsignedInt,Integer.parseUnsignedInt", "Long.parseLong,Long.valueOf",
            "Long.parseUnsignedLong,Long.parseUnsignedLong"})
    public void normalizesEquivalentParsersOnlyForTheValidatedBaseAndInput(String check, String use) {
        paths(check + "(s, 16)", use + "(s, 16)", use + "(s, 10)");
        paths(check + "(s, 10)", use + "(s)", use + "(s, 8)");
        paths(check + "(s, 2)", use + "(s, 2)", use + "(other, 2)");
        if (check.startsWith("Integer.") || check.startsWith("Long.")) {
            paths(check + "(s, 0, 2, 16)", check + "(s, 0, 2, 16)", check + "(s, 1, 3, 16)");
        }
    }

    public void paths(String check, String safe, String risk) {
        String source = """
                class Reader {
                    public long local(String s, String other, boolean flag) {
                        try { %1$s; } catch (NumberFormatException e) { return 0; }
                        return flag ? %2$s : %3$s;
                    }
                    private boolean valid(String s) {
                        try { %1$s; return true; } catch (NumberFormatException e) { return false; }
                    }
                    public long predicate(String s, String other, boolean flag) {
                        if (!valid(s)) { return 0; }
                        return flag ? %2$s : %3$s;
                    }
                    private void validate(String s) {
                        try { %1$s; } catch (NumberFormatException e) { throw new IllegalArgumentException(e); }
                    }
                    public long checked(String s, String other, boolean flag) {
                        validate(s);
                        return flag ? %2$s : %3$s;
                    }
                }
                """.formatted(check, safe, risk);
        assertThat(RuleTests.lines(rule, source)).as(source).containsExactly(4, 11, 18);
    }

    @Test
    public void localExitDoesNotRejectTheCallersInputOrProveMutableSlices() {
        String source = """
                class Reader {
                    private void tryValue(String s) {
                        try { Integer.parseInt(s, 16); } catch (NumberFormatException e) { return; }
                    }
                    public int again(String s) {
                        tryValue(s);
                        return Integer.parseInt(s, 16);
                    }
                    public int rewrite(String s, String other) {
                        try { Integer.parseInt(s, 16); } catch (NumberFormatException e) { return 0; }
                        s = other;
                        return Integer.parseInt(s, 16);
                    }
                    public int mutable(StringBuilder text) {
                        try { Integer.parseInt(text, 0, 2, 16); } catch (NumberFormatException e) { return 0; }
                        text.setCharAt(0, 'g');
                        return Integer.parseInt(text, 0, 2, 16);
                    }
                    public int unknown(String s, int radix) {
                        try { Integer.parseInt(s, radix); } catch (NumberFormatException e) { return 0; }
                        return Integer.parseInt(s, 10);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(7, 12, 17, 21);
    }

    @ParameterizedTest
    @CsvSource({"2,toBinaryString", "8,toOctalString", "16,toHexString"})
    public void bitStringsAreUnsignedEvenWhenTheInputIsSigned(int radix, String method) {
        String source = """
                class Reader {
                    public void accept(int number, long wide) {
                        Integer.parseUnsignedInt(Integer.%1$s(number), %2$d);
                        Integer.parseInt(Integer.%1$s(number), %2$d);
                        Long.parseLong(Integer.%1$s(number), %2$d);
                        Long.parseLong(Long.%1$s(wide), %2$d);
                        Long.parseUnsignedLong(Long.%1$s(wide), %2$d);
                        Long.parseUnsignedLong(Long.%1$s(wide), 10);
                    }
                }
                """.formatted(method, radix);
        assertThat(RuleTests.lines(rule, source)).containsExactly(4, 6, 8);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 8, 10, 16, 24, 36})
    public void matchesTheWidthAndSignOfTheFormattedNumber(int radix) {
        String source = """
                class Reader {
                    public void accept(int number, long wide) {
                        Integer.parseInt(Integer.toString(number, %1$d), %1$d);
                        Integer.parseUnsignedInt(Integer.toString(number, %1$d), %1$d);
                        Long.parseLong(Integer.toUnsignedString(number, %1$d), %1$d);
                        Long.parseLong(Long.toUnsignedString(wide, %1$d), %1$d);
                        Long.parseUnsignedLong(Long.toUnsignedString(wide, %1$d), %1$d);
                    }
                }
                """.formatted(radix);
        assertThat(RuleTests.lines(rule, source)).containsExactly(4, 6);
    }
}
