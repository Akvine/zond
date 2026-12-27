package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.datetime.DatePatternRule;
import ru.akvine.zond.rules.datetime.LenientLegacyDateRule;
import ru.akvine.zond.rules.datetime.NormalizedDateAcceptedRule;
import ru.akvine.zond.rules.datetime.StrictYearOfEraRule;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class CalendarValidityPrecisionTest {
    private static final String VALIDATE = """
            import java.time.*;
            import java.time.format.*;
            import java.util.*;
            class Invoice {
                public boolean isDate(String value) {
                    DateTimeFormatter parser = %s;
                    try {
                        LocalDate.parse(value, parser);
                        return true;
                    } catch (DateTimeParseException ex) {
                        return false;
                    }
                }
            }
            """;
    private static final String LEGACY = """
            import java.text.*;
            class Invoice {
                public boolean isDate(String value, boolean policy) {
                    SimpleDateFormat parser = new SimpleDateFormat("yyyy-MM-dd");
                    %s
                    try { parser.parse(value); return true; }
                    catch (ParseException failure) { return false; }
                }
            }
            """;

    @Test
    public void verifiesLeapDaysAndMonthEndOnJdk() throws ParseException {
        DateTimeFormatter smart = DateTimeFormatter.ofPattern("uuuu-MM-dd");
        DateTimeFormatter strict = smart.withResolverStyle(ResolverStyle.STRICT);
        DateTimeFormatter era = DateTimeFormatter.ofPattern("yyyy-MM-dd").withResolverStyle(ResolverStyle.STRICT);
        assertThat(LocalDate.parse("2023-02-29", smart)).isEqualTo(LocalDate.of(2023, 2, 28));
        assertThat(LocalDate.parse("2026-04-31", smart)).isEqualTo(LocalDate.of(2026, 4, 30));
        assertThatThrownBy(() -> LocalDate.parse("2023-02-29", strict)).isInstanceOf(DateTimeParseException.class);
        assertThatThrownBy(() -> LocalDate.parse("2024-02-29", era)).isInstanceOf(DateTimeParseException.class);
        assertThat(LocalDate.parse("2024-02-29", strict)).isEqualTo(LocalDate.of(2024, 2, 29));
        SimpleDateFormat legacy = new SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT);
        assertThat(legacy.format(legacy.parse("2023-02-29"))).isEqualTo("2023-03-01");
        legacy.setLenient(false);
        assertThatThrownBy(() -> legacy.parse("2023-02-29")).isInstanceOf(ParseException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "DateTimeFormatter.ofPattern(\"uuuu-MM-dd\")",
            "DateTimeFormatter.ofPattern(\"dd.MM.yyyy\").withLocale(Locale.ROOT)",
            "DateTimeFormatter.ofPattern(\"yyyy-MM-dd\").withResolverStyle(ResolverStyle.LENIENT)",
            "DateTimeFormatter.ofPattern(\"uuuu-MM-dd\").withResolverStyle(ResolverStyle.STRICT)"
                    + ".withResolverStyle(ResolverStyle.SMART)",
            "new DateTimeFormatterBuilder().parseStrict().appendPattern(\"dd/MM/uuuu\").toFormatter(Locale.ROOT)"
    })
    public void distinguishesResolverFromLexicalParsing(String formatter) {
        assertThat(new NormalizedDateAcceptedRule().checkContext(sample(VALIDATE.formatted(formatter)))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "DateTimeFormatter.ISO_LOCAL_DATE",
            "DateTimeFormatter.ofPattern(\"uuuu-M-d\").withResolverStyle(ResolverStyle.STRICT)",
            "DateTimeFormatter.ofPattern(\"uuuu-MM-dd\").withResolverStyle(runtimePolicy())",
            "DateTimeFormatter.ofPattern(\"yyyy-MM-dd G\").withResolverStyle(ResolverStyle.STRICT)",
            "DateTimeFormatter.ofPattern(\"uuuu-MM-dd 'yyyy'\").withResolverStyle(ResolverStyle.STRICT)",
            "domain.DateTimeFormatter.ofPattern(\"yyyy-MM-dd\")",
            "new DateTimeFormatterBuilder().appendPattern(\"yyyy-MM-dd\")"
                    + ".parseDefaulting(java.time.temporal.ChronoField.ERA, 1).toFormatter()"
                    + ".withResolverStyle(ResolverStyle.STRICT)"
    })
    public void keepsStrictUnknownAndCustomFormatsQuiet(String formatter) {
        assertThat(new NormalizedDateAcceptedRule().checkContext(sample(VALIDATE.formatted(formatter)))).isEmpty();
        assertThat(new StrictYearOfEraRule().checkContext(sample(VALIDATE.formatted(formatter)))).isEmpty();
    }

    @Test
    public void validationRequiresSuccessfulPathAndDefinitiveReturn() {
        NormalizedDateAcceptedRule rule = new NormalizedDateAcceptedRule();
        String pattern = "DateTimeFormatter.ofPattern(\"uuuu-MM-dd\")";
        String validator = VALIDATE.formatted(pattern);
        assertThat(rule.checkContext(sample(validator.replace("return true;", "return extraCheck(value);")))).isEmpty();
        assertThat(rule.checkContext(sample(validator.replace("return true;", "return false;")
                .replace("ex) {\n            return false;", "ex) {\n            return true;")))).isEmpty();
        assertThat(rule.checkContext(sample(validator.replace("LocalDate.parse(value, parser);",
                "LocalDate day = LocalDate.parse(value, parser); return day.format(parser).equals(value);")
                .replace("return true;", "")))).isEmpty();
        assertThat(rule.checkContext(sample(validator.replace("return true;",
                "if (otherCheck(value)) { return false; } return true;")))).isEmpty();
        assertThat(rule.checkContext(sample(validator.replace("return true;", "return !value.isBlank();")))).isEmpty();
    }

    @Test
    public void followsAListOfFormatsAndReportsTheParseSiteOnce() {
        NormalizedDateAcceptedRule rule = new NormalizedDateAcceptedRule();
        String code = """
                import java.time.*;
                import java.time.format.*;
                import java.util.List;
                class Invoice {
                    private static final List<DateTimeFormatter> AVAILABLE = List.of(
                        DateTimeFormatter.ISO_LOCAL_DATE, DateTimeFormatter.ofPattern("dd.MM.yyyy"),
                        DateTimeFormatter.ofPattern("yyyy/MM/dd"));
                    public DateTimeFormatter choose(String raw) {
                        for (DateTimeFormatter candidate : AVAILABLE) {
                            try { LocalDate.parse(raw, candidate); return candidate; }
                            catch (DateTimeParseException ignored) { }
                        }
                        return null;
                    }
                }
                """;
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("return candidate;", "return null;")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "parser.setLenient(false);", "parser.setLenient(policy);",
            "DateFormat alias = parser; alias.setLenient(false);",
            "parser.setLenient(true); parser.setLenient(false);",
            "parser.setCalendar(java.util.Calendar.getInstance());",
            "configure(parser);", "parser.getCalendar().setLenient(false);"
    })
    public void legacyChecksAdmitStrictnessOrUnknownConfiguration(String setup) {
        assertThat(new LenientLegacyDateRule().checkContext(sample(LEGACY.formatted(setup)))).isEmpty();
    }

    @Test
    public void legacyConfigurationOrderMatters() {
        LenientLegacyDateRule rule = new LenientLegacyDateRule();
        assertThat(rule.checkContext(sample(LEGACY.formatted("")))).hasSize(1);
        assertThat(rule.checkContext(sample(LEGACY.formatted("parser.setLenient(false); parser.setLenient(true);"))))
                .hasSize(1);
        assertThat(rule.checkContext(sample(LEGACY.formatted("").replace("java.text", "domain")
                .replace("class Invoice", "class SimpleDateFormat {} class Invoice")))).isEmpty();
    }

    @Test
    public void reportsAllPatternIssuesAtOneLocationAndHonorsQuotedFields() {
        DatePatternRule rule = new DatePatternRule();
        String source = """
                import java.time.format.DateTimeFormatter;
                class Invoice {
                    public DateTimeFormatter format() { return DateTimeFormatter.ofPattern("YYYY-MM-dd hh:mm:ss"); }
                }
                """;
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("недельный", "AM/PM"));
        for (String valid : java.util.List.of("YYYY-'W'ww-e", "HH:mm 'hh'", "uuuu-MM-dd 'YYYY'",
                "yyyy-DDD", "hh:mm B", "KK:mm a")) {
            assertThat(RuleTests.check(rule, source.replace("YYYY-MM-dd hh:mm:ss", valid))).isEmpty();
        }
        assertThat(RuleTests.check(rule, source.replace("java.time.format", "domain"))).isEmpty();
        assertThat(RuleTests.check(rule, source.replace("DateTimeFormatter.ofPattern", "CustomPattern.ofPattern")))
                .isEmpty();
        String imported = source.replace("DateTimeFormatter.ofPattern", "ofPattern")
                .replace("class Invoice", "import static java.time.format.DateTimeFormatter.ofPattern; class Invoice");
        assertThat(RuleTests.check(rule, imported)).hasSize(1);
    }
}
