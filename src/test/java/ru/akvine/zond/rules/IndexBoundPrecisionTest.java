package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IndexWithoutLengthCheckRule;
import ru.akvine.zond.rules.support.RegexFacts;

import static org.assertj.core.api.Assertions.assertThat;

public class IndexBoundPrecisionTest {
    @Test
    public void aDecimalPointInTheSameBigDecimalGuaranteesANonemptyFraction() {
        String source = """
                import java.math.BigDecimal;
                class Decimals {
                    void run(BigDecimal number, BigDecimal other) {
                        if (number.toPlainString().contains(".")) {
                            use(number.toPlainString().split("\\\\.")[1]);
                            use(other.toPlainString().split("\\\\.")[1]);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source)).containsExactly(6);
    }

    @Test
    public void aFormatValidatorIsEvidenceOnlyForTheMatchingSelectorValueAndPattern() {
        String source = """
                class Screen {
                    static final Pattern TIME = Pattern.compile("^\\\\d+:\\\\d+:\\\\d+$");
                    void submit(Kind type, Field field, Field other) {
                        boolean valid = check(type, field);
                        if (!valid) { return; }
                        convert(field, type);
                    }
                    boolean check(Kind mode, Field data) {
                        switch (mode) {
                            case TIME:
                                if (data == null || !TIME.matcher(data.getValue()).find()) { return false; }
                        }
                        return true;
                    }
                    private void convert(Field input, Kind kind) {
                        Object value = input.getValue();
                        switch (kind) {
                            case TIME: read(value.toString()); break;
                        }
                    }
                    private void read(String text) {
                        String[] parts = text.split(":");
                        use(parts[2]);
                    }
                }
                """;
        assertThat(RuleTests.check(new IndexWithoutLengthCheckRule(), source))
                .extracting(Violation::confidence).containsExactly(Confidence.SUSPICION);
        for (String change : new String[] { source.replace("check(type, field)", "check(type, other)"),
                source.replace("case TIME: read", "case OTHER: read"), source.replace("!valid", "valid"),
                source.replace("+:\\\\d+$", "+$") }) {
            assertThat(RuleTests.check(new IndexWithoutLengthCheckRule(), change)).as(change)
                    .extracting(Violation::confidence).doesNotContain(Confidence.SUSPICION);
        }
    }

    @Test
    public void verifiesThatEveryMatchingAlternativeRetainsTheRequestedPart() {
        String source = """
                class Token {
                    private static Pattern ADDRESS = Pattern.compile("^([01]?\\\\d|2[0-4])$");
                    private static Pattern MASKED = Pattern.compile("^([01]?\\\\d|2[0-4])/(\\\\d|[12]\\\\d|3[012])$");
                    static boolean valid(String text) {
                        return !text.isBlank() && (ADDRESS.matcher(text).matches() || MASKED.matcher(text).matches());
                    }
                    String read(String text) {
                        if (!valid(text) || !text.contains("/")) { return ""; }
                        return text.split("/")[1];
                    }
                }
                """;
        assertThat(RuleTests.check(new IndexWithoutLengthCheckRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source.replace(" || !text.contains(\"/\")", "")))
                .containsExactly(9);
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source.replace("3[012])$", "3[012])?$")))
                .containsExactly(9);
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source.replace("!valid(text) || ", "")))
                .containsExactly(9);
        assertThat(RuleTests.check(new IndexWithoutLengthCheckRule(),
                source.replace("!valid(text) || ", "").replace("split(\"/\")", "split(\"/\", -1)"))).isEmpty();
    }

    @Test
    public void boundsPatternReasoningAndDoesNotAssumeOptionalGroupsMatch() {
        assertThat(RegexFacts.analyze("\\d+:(\\d{2}):(\\d{2})", ':').orElseThrow().retained()).isEqualTo(2);
        assertThat(RegexFacts.analyze("^([0-9]+)(?:KB|MB)?$", ':').orElseThrow().numericFirstGroup()).isTrue();
        assertThat(RegexFacts.analyze("([0-9]+)?abc", ':').orElseThrow().numericFirstGroup()).isFalse();
        assertThat(RegexFacts.analyze("([0-9]+)|abc", ':').orElseThrow().numericFirstGroup()).isFalse();
        assertThat(RegexFacts.analyze("a:(b|)", ':').orElseThrow().retained()).isZero();
        assertThat(RegexFacts.analyze("a:(?=b)", ':')).isEmpty();
        assertThat(RegexFacts.analyze("(".repeat(80) + "0" + ")".repeat(80), ':')).isEmpty();
        assertThat(RegexFacts.analyze("0".repeat(3000), ':')).isEmpty();
    }

    @Test
    public void transfersOnlyTheSameParsedPartAlongTheCallChain() {
        String source = """
                class Input {
                    void run(Form form, Form other) { check(form); convert(form); }
                    void check(Form data) {
                        String[] parts = data.getInput().trim().split(",");
                        try { Double.parseDouble(parts[1]); }
                        catch (NumberFormatException e) { throw new IllegalArgumentException(e); }
                    }
                    void convert(Form data) {
                        String[] columns = data.getInput().trim().split(",");
                        Double.parseDouble(columns[1]);
                    }
                }
                """;
        assertThat(RuleTests.check(new IndexWithoutLengthCheckRule(), source)).hasSize(2)
                .last().satisfies(item -> assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION));
        for (String change : new String[] { source.replace("check(form)", "check(other)"),
                source.replace("columns[1]", "columns[2]"), source.replace("check(form); convert(form)", "convert(form); check(form)") }) {
            assertThat(RuleTests.check(new IndexWithoutLengthCheckRule(), change)).extracting(Violation::confidence)
                    .doesNotContain(Confidence.SUSPICION);
        }
    }

    @Test
    public void enforcesTheRequestedIndexDirectionAndCurrentValue() {
        String source = """
                class Reads {
                    void run(String a, String b, String c, String d, String e, String f) {
                        if (a.length() > 1) { a.charAt(2); }
                        if (b.length() < 3) { b.charAt(2); }
                        if (2 < c.length()) { c.charAt(2); }
                        if (d.length() >= 3) { d = read(); d.charAt(2); }
                        if (e.length() < 3) { return; }
                        e.charAt(2);
                        if (!f.isEmpty()) { f.substring(0, 3); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source)).containsExactly(3, 4, 6, 9);
    }

    @Test
    public void disallowsEmptyTailsAndInsufficientArrayChecks() {
        String source = """
                class Parser {
                    void run(String text) {
                        String[] parts = text.split(",");
                        if (parts.length > 1) { use(parts[2]); }
                        if (parts.length <= 1) { use(parts[1]); }
                        if (!text.contains(",")) { return; }
                        use(parts[1]);
                        if (parts[1].length() < 3) { use(parts[1]); }
                        if (parts.length > 2) { use(parts[2]); }
                        use(parts[2]);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source)).containsExactly(4, 5, 7, 10);
    }

    @Test
    public void successfulReadsOnlyProtectDominatedAccessesToTheSameValue() {
        String source = """
                class Parser {
                    String strip(String clause) {
                        String text = clause.trim();
                        if (text.startsWith("where") && Character.isWhitespace(text.charAt(5))) {
                            return text.substring(6);
                        }
                        return text;
                    }
                    void handle(String a, String b, boolean flag) {
                        if (a.charAt(0) == '-' && flag) {}
                        else if (a.charAt(0) == '+') {}
                        if (flag && b.charAt(0) == '-') {}
                        else if (b.charAt(0) == '+') {}
                    }
                }
                """;
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source)).containsExactly(4, 10, 12, 13);
    }

    @Test
    public void calculatesMinimumDecimalAndUuidLengths() {
        String source = """
                class Formatter {
                    String format(long amount) {
                        if (amount > 99) {
                            String digits = Long.toString(amount);
                            return digits.substring(0, digits.length() - 2);
                        }
                        return "";
                    }
                    char last() {
                        String text = UUID.randomUUID().toString().replace("-", "");
                        return text.charAt(32);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source)).containsExactly(11);
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source.replace("> 99", ">= 9")))
                .containsExactly(5, 11);
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source.replace("> 99", "< 99")))
                .containsExactly(5, 11);
    }

    @Test
    public void countsOnlyGuaranteedAppendsAndDoesNotAssumeCapacityIsContent() {
        String source = """
                class Url {
                    String compose(String url, List<String> parameters) {
                        StringBuilder builder = new StringBuilder(32);
                        builder.append(url).append("?");
                        for (String value : parameters) { builder.append(value).append("&"); }
                        String result = builder.toString();
                        return result.substring(0, result.length() - 1);
                    }
                }
                """;
        assertThat(RuleTests.check(new IndexWithoutLengthCheckRule(), source)).isEmpty();
        for (String change : new String[] {"", "builder.append(url);", "builder.append(url).append(\"?\"); clear(builder);",
                "builder.append(url).append(\"?\"); builder.setLength(0);"}) {
            assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(),
                    source.replace("builder.append(url).append(\"?\");", change))).containsExactly(7);
        }
    }

    @Test
    public void protectsOnlyTheSecondSplitWhenValidationCannotBeSkipped() {
        String source = """
                class Importer {
                    public void accept(String row) {
                        verify(row);
                        save(row);
                    }
                    private void verify(String input) {
                        if (!input.contains(",")) { throw new IllegalArgumentException(); }
                        String[] columns = input.trim().split(",");
                        try { Double.parseDouble(columns[1]); }
                        catch (NumberFormatException exception) { throw new IllegalArgumentException(exception); }
                    }
                    private void save(String data) {
                        Double.parseDouble(data.trim().split(",")[1]);
                    }
                }
                """;
        IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();
        assertThat("item,".split(",")).hasSize(1);
        assertThat(RuleTests.lines(rule, source)).containsExactly(9);
        assertThat(RuleTests.lines(rule, source.replace("verify(row);", "if (enabled()) { verify(row); }")))
                .containsExactly(9, 13);
        assertThat(RuleTests.lines(rule, source.replace("verify(row);", "verify(row); row = next();")))
                .containsExactly(9, 13);
        assertThat(RuleTests.lines(rule, source.replace("data.trim()", "data"))).containsExactly(9, 13);
        assertThat(RuleTests.lines(rule, source.replace("NumberFormatException", "RuntimeException")
                .replace("throw new IllegalArgumentException(exception);", "errors.add(exception);")))
                .containsExactly(13);
    }
}
