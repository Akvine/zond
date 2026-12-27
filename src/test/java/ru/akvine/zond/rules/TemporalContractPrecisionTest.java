package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.datetime.InstantUnsupportedUnitRule;
import ru.akvine.zond.rules.datetime.InvalidTemporalLiteralRule;
import ru.akvine.zond.rules.datetime.LocalTimeInClockGapRule;
import ru.akvine.zond.rules.datetime.UnsupportedTemporalUnitRule;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class TemporalContractPrecisionTest {
    private static final String METHOD = """
            import java.time.*;
            import java.time.temporal.ChronoUnit;
            class Invoice {
                public Object calculate(Instant input, String text, long amount) {
                    %s
                }
            }
            """;

    @Test
    public void verifiesContractsOnJdk() {
        assertThatThrownBy(() -> Instant.EPOCH.plus(0, ChronoUnit.YEARS)).isInstanceOf(DateTimeException.class);
        assertThatThrownBy(() -> Duration.of(0, ChronoUnit.MONTHS)).isInstanceOf(DateTimeException.class);
        assertThatThrownBy(() -> Duration.between(LocalDate.EPOCH, LocalDate.EPOCH))
                .isInstanceOf(DateTimeException.class);
        assertThat(LocalDate.EPOCH.plus(Duration.ZERO)).isEqualTo(LocalDate.EPOCH);
        assertThat(Duration.of(1, ChronoUnit.DAYS)).isEqualTo(Duration.ofHours(24));
        LocalDateTime gap = LocalDateTime.of(2024, 3, 31, 2, 30);
        ZoneId zone = ZoneId.of("Europe/Paris");
        assertThat(gap.atZone(zone).toLocalDateTime()).isEqualTo(gap.plusHours(1));
        assertThat(zone.getRules().getValidOffsets(LocalDateTime.of(2024, 10, 27, 2, 30))).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"LocalDate.parse(\"2023-02-29\")", "Period.parse(\"PT1M\")",
            "Instant.parse(\"2024-01-01T10:20:30\")", "java.time.YearMonth.parse(\"2025-13\")",
            "Duration.parse(\"P1M\")", "OffsetDateTime.parse(\"2020-12-30T09:30\")", "Year.parse(\"\")"})
    public void invalidConstantWithNoHandler(String expression) {
        InvalidTemporalLiteralRule rule = new InvalidTemporalLiteralRule();
        String code = METHOD.formatted("return " + expression + ";");
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        String guarded = METHOD.formatted("try { return " + expression
                + "; } catch (DateTimeException badInput) { return null; }");
        assertThat(rule.checkContext(sample(guarded))).isEmpty();
    }

    @Test
    public void distinguishesOverloadsVariablesAndHelpers() {
        String body = """
                LocalDate.parse("2024-02-29");
                LocalTime.parse(text);
                Period.parse("P1M");
                Duration.parse("PT1M");
                LocalDate.parse("31/12/2024", java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu"));
                CustomDate.parse("11-25");
                if (false) { Year.parse(""); }
                String missingDay = "2024-02";
                return LocalDate.parse(missingDay);
                """;
        InvalidTemporalLiteralRule rule = new InvalidTemporalLiteralRule();
        assertThat(rule.checkContext(sample(METHOD.formatted(body)))).hasSize(1);
        assertThat(rule.checkContext(sample(METHOD.formatted(body)
                .replace("java.time.*", "domain.LocalDate")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"input.plus(amount, ChronoUnit.MONTHS)", "input.minus(0, ChronoUnit.YEARS)",
            "input.until(input, ChronoUnit.WEEKS)", "Instant.EPOCH.truncatedTo(ChronoUnit.DECADES)",
            "Instant.now().plusSeconds(5).plus(1, ChronoUnit.CENTURIES)"})
    public void instantKeepsItsOwnRuleWithoutDuplicates(String expression) {
        String code = METHOD.formatted("return " + expression + ";");
        InstantUnsupportedUnitRule rule = new InstantUnsupportedUnitRule();
        assertThat(RuleTests.check(rule, code)).hasSize(1);
        assertThat(new UnsupportedTemporalUnitRule().checkContext(sample(code))).isEmpty();
        assertThat(RuleTests.check(rule, code.replace("ChronoUnit.", "CustomUnit."))).isEmpty();
        assertThat(RuleTests.check(rule, METHOD.formatted(
                "try { return " + expression + "; } catch (DateTimeException ex) { return null; }"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Duration.of(1, ChronoUnit.FOREVER)",
            "Duration.between(LocalDate.now(), LocalDate.EPOCH)", "LocalTime.NOON.plus(1, ChronoUnit.DAYS)",
            "LocalDate.EPOCH.plus(Duration.ofHours(24))", "Year.of(2020).plus(1, ChronoUnit.MONTHS)",
            "LocalDate.EPOCH.minus(1, ChronoUnit.NANOS)", "Duration.ZERO.plus(1, ChronoUnit.YEARS)"})
    public void throwsForUnsupportedUnits(String expression) {
        UnsupportedTemporalUnitRule rule = new UnsupportedTemporalUnitRule();
        assertThat(rule.checkContext(sample(METHOD.formatted("return " + expression + ";")))).hasSize(1);
        assertThat(rule.checkContext(sample(METHOD.formatted(
                "try { return " + expression + "; } catch (DateTimeException ex) { return null; }")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Duration.of(1, ChronoUnit.DAYS)", "Duration.between(input, input.plusSeconds(5))",
            "LocalDate.EPOCH.plus(Duration.ofMinutes(0))", "LocalDate.now().plus(Duration.ZERO)",
            "LocalDate.EPOCH.plus(Period.ofMonths(1))", "LocalDate.of(2025, 2, 3).plus(1, ChronoUnit.MONTHS)",
            "input.plus(1, custom.MONTHS)", "input.minus(3, ChronoUnit.DAYS)", "other.plus(5, ChronoUnit.FOREVER)"})
    public void supportedOrUnknownOperations(String expression) {
        assertThat(new UnsupportedTemporalUnitRule().checkContext(sample(METHOD.formatted("return " + expression + ";"))))
                .isEmpty();
    }

    @Test
    public void gapIsDifferentFromRepeatedHoursAndUnknownZones() {
        LocalTimeInClockGapRule rule = new LocalTimeInClockGapRule();
        String source = METHOD.formatted("""
                ZoneId zone = ZoneId.of("America/New_York");
                LocalDateTime local = LocalDateTime.parse("2024-03-10T02:30");
                return local.atZone(zone);
                """);
        assertThat(rule.checkContext(sample(source))).hasSize(1);
        assertThat(rule.checkContext(sample(source.replace("America/New_York", "UTC")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("America/New_York", "Unknown/Foo")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("2024-03-10T02:30", "2024-11-03T01:30")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("\"2024-03-10T02:30\"", "text")))).isEmpty();
    }
}
