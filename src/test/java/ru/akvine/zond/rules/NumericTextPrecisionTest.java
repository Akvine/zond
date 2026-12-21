package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class NumericTextPrecisionTest {
    private final UnhandledNumberFormatRule rule = new UnhandledNumberFormatRule();

    @Test
    public void parseConstantsUsingActualJdkRulesIncludingRadixAndOverflow() {
        String source = """
                class Reader {
                    public void parse() {
                        Integer.parseInt("2147483648");
                        Long.parseLong("-9223372036854775808");
                        Byte.parseByte("80", 16);
                        Short.parseShort("ff", 16);
                        Integer.parseInt("199", 8);
                        Integer.parseInt("101", 1);
                        Double.parseDouble("nan");
                        Float.parseFloat("NaN");
                        try { Long.parseLong(""); } catch (RuntimeException expected) {}
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, source);
        assertThat(findings).extracting(Violation::line).containsExactly(3, 5, 7, 8, 9);
        assertThat(findings).extracting(Violation::confidence).containsOnly(Confidence.CONFIRMED);
    }

    @Test
    public void wrongPatternBranchOrReassignmentCannotProveAValidInput() {
        String source = """
                class Reader {
                    public void run(String value, String replacement) {
                        if (value.matches("[a-z]+")) { Integer.parseInt(value); }
                        if (!value.matches("[0-9]+")) { Integer.parseInt(value); }
                        if (value.matches("[0-9]{2}")) { Integer.parseInt(value); }
                        if (value.matches("[0-9]{3}")) { Integer.parseInt(value, 8); }
                        if (replacement.matches("[0-9]+")) {
                            replacement = value;
                            Long.parseLong(replacement);
                        }
                        Matcher matcher = Pattern.compile("([A-Z]+)").matcher(value);
                        if (matcher.matches()) { Integer.parseInt(matcher.group(1)); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(3, 4, 6, 9, 12);
    }

    @Test
    public void digitSlicesMustFitTheTargetWidth() {
        String source = """
                class Reader {
                    public void run(String text) {
                        Integer.parseInt(text.replaceAll("[^\\\\d]", "").substring(9, 11));
                        String digits = text.replaceAll("\\\\D", "");
                        Long.parseLong(digits.substring(0, 18));
                        Byte.parseByte(digits.substring(0, 3));
                        Integer.parseInt(digits.substring(0, 0));
                        Integer.parseInt(text.substring(9, 11));
                        Integer.parseInt(text.replaceAll("[^0-9]", "-").substring(0, 3));
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(6, 7, 8, 9);
    }

    @Test
    public void checkPrefixRangeAndConstructionOfDecimalSeconds() {
        String source = """
                import java.time.Duration;
                class Reader {
                    public void run(long amount, Duration duration) {
                        if (amount > 99) {
                            String text = Long.toString(amount);
                            Long.parseLong(text.substring(0, text.length() - 2));
                            Long.parseLong(text.substring(0, text.length() - 4));
                        }
                        int seconds = duration.toSecondsPart();
                        int millis = duration.toMillisPart();
                        Double.parseDouble(seconds + "." + millis);
                        Double.parseDouble(seconds + "." + duration.toSecondsPart());
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(7, 12);
    }

    @Test
    public void rejectEscapingOrModifiedDateBuilders() {
        String source = """
                import org.joda.time.DateTime;
                class Reader {
                    public long date(DateTime date) {
                        StringBuilder text = new StringBuilder();
                        text.append(date.getYear());
                        if (date.getDayOfMonth() < 10) { text.append("0"); }
                        text.append(date.getDayOfMonth());
                        return Long.parseLong(text.toString());
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("text.append(\"0\")", "mutate(text)"))).containsExactly(8);
        assertThat(RuleTests.lines(rule, source.replace("org.joda.time", "my.library"))).containsExactly(8);
        assertThat(RuleTests.lines(rule, source.replace("text.append(date.getYear());", "text.append(\"-\");")))
                .containsExactly(8);
    }

    @Test
    public void deferredConversionIsOutsideTheSubmittingThreadsCatch() {
        String source = """
                class Jobs {
                    public void submit(String value) {
                        try {
                            executor.submit(() -> Integer.parseInt(value));
                            Integer.parseInt(value);
                        } catch (RuntimeException ex) { log(ex); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(4);
    }

    @Test
    public void testSupportDoesNotImplyProductionValidation() {
        String code = "class InputBuilder { public long number(String text) { return Long.parseLong(text); } }";
        assertThat(RuleTests.check(rule, Path.of("src/test/java/InputBuilder.java"), code))
                .extracting(Violation::confidence).containsExactly(Confidence.SUSPICION);
        assertThat(RuleTests.check(rule, Path.of("src/main/java/InputBuilder.java"), code))
                .extracting(Violation::confidence).doesNotContain(Confidence.SUSPICION);
    }

    @Test
    public void digitsAloneDoNotBoundAnIntegerAndShortGuardsDo() {
        String source = """
                class Reader {
                    public void read(String text) {
                        if (text.matches("[0-9]+")) { Integer.parseInt(text); }
                        if (text.matches("[0-9]{1,9}")) { Integer.parseInt(text); }
                        if (text.matches("[0-9]{10}")) { Integer.parseInt(text); }
                        if (text.matches("[0-9]+") && text.length() <= 9) { Integer.parseInt(text); }
                        if (text.matches("([1-9]|[1-9][0-9]|1[01][0-9]|12[0-7])")) { Byte.parseByte(text); }
                        if (text.matches("[0-9]+") && text.length() > 5) { Short.parseShort(text); }
                        if (text.matches("[0-9]+") && 19 > text.length()) { Long.parseLong(text); }
                        if (text.matches("[0-9]+")) { Double.parseDouble(text); }
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, source);
        assertThat(findings).extracting(Violation::line).containsExactly(3, 5, 8);
        assertThat(findings).allSatisfy(finding -> {
            assertThat(finding.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
            assertThat(finding.message()).contains("диапазон", "NumberFormatException");
        });
    }

    @Test
    public void groupsHaveIndependentWidthsAndLongPatternsSaturate() {
        String source = """
                class Reader {
                    public void read(String text) {
                        Matcher digits = Pattern.compile("([0-9]+)(mb|gb)").matcher(text);
                        if (digits.matches()) { Long.parseLong(digits.group(1)); }
                        Matcher shortCode = Pattern.compile("([0-9]{1,9}):[0-9]+").matcher(text);
                        if (shortCode.matches()) { Integer.parseInt(shortCode.group(1)); }
                        if (text.matches("([0-9]{100000}){100000}")) { Long.parseLong(text); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(4, 7);
    }

    @Test
    public void exactMaskWidthSurvivesSplitAndBinaryPadding() {
        String source = """
                import org.apache.commons.lang3.StringUtils;
                class Reader {
                    public static boolean valid(String text) {
                        return text.matches("label") || text.matches("[0-9]+/([0-9]|[12][0-9]|3[012])");
                    }
                    public long mask(String input) {
                        if (!valid(input) || !input.contains("/")) { return 0; }
                        String[] parts = input.split("/");
                        int bits = Integer.parseInt(parts[1]);
                        return Long.parseLong(StringUtils.rightPad(StringUtils.leftPad("", Integer.parseInt(parts[1]), "1"), 32, "0"), 2);
                    }
                }
                """;
        assertThat(RuleTests.check(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("3[012]", "9[0-9]"))).containsExactly(10);
        assertThat(RuleTests.lines(rule, source.replace("3[012]", "[0-9]+"))).containsExactly(9, 10, 10);
        assertThat(RuleTests.lines(rule, source.replace("3[012]", "ABC"))).containsExactly(9, 10, 10);
        assertThat(RuleTests.lines(rule, source.replace(", 32,", ", 64,"))).containsExactly(10);
        assertThat(RuleTests.lines(rule, source.replace("\"1\"", "\"2\""))).containsExactly(10);
        assertThat(RuleTests.lines(rule, source.replace("valid(input)", "valid(other)"))).containsExactly(9, 10, 10);
    }

    @Test
    public void changingOrLeakingAMatcherInvalidatesItsCaptureContract() {
        String source = """
                import java.util.regex.*;
                class Reader {
                    public void read(String data, Pattern another) {
                        Matcher digits = Pattern.compile("([0-9]{1,5})").matcher(data);
                        if (digits.matches()) { Integer.parseInt(digits.group(1)); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        for (String change : List.of("digits.usePattern(another);", "alter(digits);",
                "Matcher alias = digits; alias.usePattern(another);")) {
            assertThat(RuleTests.lines(rule, source.replace("if (digits.matches())", change + " if (digits.matches())")))
                    .as(change).containsExactly(5);
        }
    }

    @Test
    public void unicodeDigitChecksAreInsufficientForFloatingPoint() {
        String source = """
                import org.apache.commons.lang3.StringUtils;
                import org.apache.commons.lang3.math.NumberUtils;
                class Reader {
                    public void parse(String input) {
                        if (StringUtils.isNumeric(input)) { Double.parseDouble(input); }
                        if (NumberUtils.isDigits(input)) { Float.parseFloat(input); }
                        if (StringUtils.isNumeric(input) && input.length() < 5) { Short.parseShort(input); }
                        if (input.matches("[0-9]{1,8}")) { Double.parseDouble(input); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(5, 6);
    }

    @Test
    public void validationMustCoverTheOriginalTextAndTheActualImplementation() {
        String source = """
                class Reader {
                    public final boolean valid(String text) {
                        return text.matches("[0-9]{1,8}");
                    }
                    public int read(String input) {
                        if (!valid(input)) { return 0; }
                        return Integer.parseInt(input);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("final boolean", "boolean"))).containsExactly(7);
        assertThat(RuleTests.lines(rule, source.replace("return text.matches", "return (text = clean(text)) != null && text.matches")))
                .containsExactly(7);
    }

    @Test
    public void radixGuardTakesSignBitAndPadCharactersIntoAccount() {
        String source = """
                import org.apache.commons.lang3.StringUtils;
                class Reader {
                    public long read() {
                        return Long.parseLong(StringUtils.leftPad("0", 63, "1"), 2);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("63", "64"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, source.replace("63", "64").replace("\"1\"", "\"x\""))).containsExactly(4);
        assertThat(RuleTests.lines(rule, source.replace("63", "15").replace(", 2);", ", 16);"))).isEmpty();
        String hex = source.replace("63", "16").replace(", 2);", ", 16);");
        assertThat(RuleTests.lines(rule, hex)).isEmpty();
        assertThat(RuleTests.lines(rule, hex.replace("\"1\"", "'f'"))).containsExactly(4);
        String leadingZero = source.replace("63", "64").replace("\"1\"", "'0'");
        assertThat(RuleTests.lines(rule, leadingZero)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("63", "2147483647"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, source.replace(", 2);", ", 1);"))).containsExactly(4);
    }
}
