package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.datetime.DroppedDurationSignRule;
import ru.akvine.zond.rules.datetime.IncompatibleTimeUnitsRule;
import ru.akvine.zond.rules.datetime.PeriodBetweenForExactIntervalRule;
import ru.akvine.zond.rules.datetime.TimePartAsTotalRule;
import ru.akvine.zond.rules.datetime.UnpaddedFractionalSecondsRule;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class TemporalUnitPrecisionTest {
    private static final String UNIT = """
            import java.time.*;
            import java.util.concurrent.TimeUnit;
            import java.time.temporal.ChronoUnit;
            import java.util.concurrent.ScheduledExecutorService;
            import org.postgresql.util.PGInterval;
            class Invoice {
                public void run(Instant now, PGInterval pg, Duration d, ScheduledExecutorService pool) throws Exception {
                    %s
                }
            }
            """;
    private static final String SIGN = """
            import java.time.*;
            import org.postgresql.util.PGInterval;
            class Converter {
                public Object convert(Duration input) {
                    %s
                    int seconds = 0;
                    if (input.toSecondsPart() > 0) {
                        seconds = input.toSecondsPart();
                    }
                    %s
                }
            }
            """;

    @Test
    public void losingDigitsAndMixingUnitsHaveDifferentEffects() {
        for (int millis : List.of(1, 5, 50, 123)) {
            Duration d = Duration.ofMillis(millis);
            double raw = Double.parseDouble("0." + d.toMillisPart());
            double proper = millis / 1000.0;
            assertThat(raw == proper).isEqualTo(millis == 123);
            assertThat(Duration.ofMillis(millis * 1000L)).isEqualTo(d.multipliedBy(1000));
        }
        assertThat(Duration.ofHours(25).toHoursPart()).isOne();
        assertThat(Duration.ofSeconds(-1).toSecondsPart()).isNegative();
        assertThat(Duration.ofMillis(-5).toMillisPart()).isEqualTo(995);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "long value = pg.getMicroSeconds(); long rest = value; d.plusMillis(rest);",
            "long epoch = now.getEpochSecond(); Instant.ofEpochMilli(epoch);",
            "Instant.ofEpochSecond(now.getEpochSecond(), d.toMillisPart());",
            "Duration.ofMinutes(TimeUnit.HOURS.toMillis(3));",
            "Duration.ofSeconds(d.toMillis());", "Thread.sleep(d.toNanos());",
            "pool.scheduleAtFixedRate(() -> {}, d.toSeconds(), d.toMillis(), TimeUnit.SECONDS);",
            "pool.schedule(() -> {}, d.toMillis(), TimeUnit.NANOSECONDS);",
            "d.plus(pg.getMicroSeconds(), ChronoUnit.MILLIS);",
            "d.minusMillis(d.toNanos() / 1000);", "d.plusNanos(1000 * d.toMillis());"
    })
    public void detectsUnitsThroughApisAndAliases(String body) {
        assertThat(units(body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "d.plus(pg.getMicroSeconds(), ChronoUnit.MICROS);",
            "d.plusNanos(pg.getMicroSeconds() * 1000L);", "d.plusMillis(pg.getMicroSeconds() / 1000);",
            "Thread.sleep(TimeUnit.NANOSECONDS.toMillis(d.toNanos()));", "Thread.sleep(d);",
            "Instant.ofEpochSecond(now.getEpochSecond(), d.toNanosPart());",
            "pool.scheduleAtFixedRate(() -> {}, 1, d.toSeconds(), TimeUnit.SECONDS);",
            "long millis = d.toMillis(); millis = d.toNanos(); d.plusNanos(millis);",
            "d.plusSeconds(d.toMillis()/1000);", "if (false) { d.plusMillis(pg.getMicroSeconds()); }",
            "long milliseconds = 3; Duration.ofHours(milliseconds);",
            "Duration.ofMillis(d.toMillis() * 2);"
    })
    public void permitsConversionsAndUnknownUnits(String body) {
        assertThat(units(body)).isEmpty();
    }

    @Test
    public void checksImportsAndLocalTypes() {
        IncompatibleTimeUnitsRule rule = new IncompatibleTimeUnitsRule();
        String source = UNIT.formatted("d.plusMillis(pg.getMicroSeconds());");
        assertThat(rule.checkContext(sample(source.replace("org.postgresql.util", "domain")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("org.postgresql.util", "domain")
                .replace("Invoice", "Invoice2") + "class PGInterval {}"))).isEmpty();
        assertThat(rule.checkContext(sample(UNIT.formatted("d.plus(pg.getMicroSeconds(), MILLIS);")
                .replace("class Invoice", "import static java.time.temporal.ChronoUnit.MILLIS; class Invoice"))))
                .hasSize(1);
    }

    @Test
    public void decimalPrecisionRequiresDigitsWithLeadingZeros() {
        UnpaddedFractionalSecondsRule rule = new UnpaddedFractionalSecondsRule();
        String text = """
                int rest = d.toMillisPart();
                String raw = "0." + rest;
                Double.valueOf(raw);
                new java.math.BigDecimal("0." + pg.getMicroSeconds());
                Float.parseFloat("0." + now.getNano());
                Double.parseDouble("0." + String.format("%03d", rest));
                Double.parseDouble("0." + 13);
                Double.parseDouble("0" + rest);
                """;
        assertThat(rule.checkContext(sample(UNIT.formatted(text)))).hasSize(3);
    }

    @Test
    public void partNeedsEvidenceOfTotalAndMayBeBounded() {
        TimePartAsTotalRule rule = new TimePartAsTotalRule();
        String method = """
                import java.time.*;
                class Invoice {
                    public long totalHours(Duration interval) { return %s.toHoursPart(); }
                }
                """;
        for (String expression : List.of("Duration.ofMinutes(60)", "Duration.ofSeconds(86399)",
                "Duration.ofHours(-23)", "Duration.ofMinutes(0)", "Duration.ZERO")) {
            assertThat(rule.checkContext(sample(method.formatted(expression)))).as(expression).isEmpty();
        }
        for (String expression : List.of("interval", "Duration.ofMinutes(1440)", "Duration.ofHours(-24)")) {
            assertThat(rule.checkContext(sample(method.formatted(expression)))).as(expression).hasSize(1);
        }
        assertThat(rule.checkContext(sample(method.formatted("interval").replace("totalHours", "displayHour"))))
                .isEmpty();
        assertThat(rule.checkContext(sample(method.formatted("interval")
                .replace("interval.toHoursPart()", "interval.toDaysPart() * 24 + interval.toHoursPart()")))).isEmpty();
    }

    @Test
    public void keepsSeparateCalendarAndClockFieldsDistinct() {
        TimePartAsTotalRule rule = new TimePartAsTotalRule();
        String source = SIGN.formatted("", "return new PGInterval(0,0,0,input.toHoursPart(),0,seconds);");
        assertThat(rule.checkContext(sample(source))).hasSize(1);
        assertThat(rule.checkContext(sample(source.replace("0,0,0,", "0,0,(int)input.toDaysPart(),")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("org.postgresql.util", "domain")))).isEmpty();
        String calendar = """
                import java.time.*;
                class Range {
                    public int totalDays(LocalDate from, LocalDate to) {
                        return Period.between(from, to).getDays();
                    }
                    public int dayComponent(Period period) { return period.getDays(); }
                }
                """;
        assertThat(rule.checkContext(sample(calendar))).isEmpty();
        assertThat(RuleTests.check(new PeriodBetweenForExactIntervalRule(), calendar)).hasSize(1);
        assertThat(RuleTests.check(new PeriodBetweenForExactIntervalRule(), calendar.replace("java.time.*",
                "domain.Period"))).isEmpty();
    }

    @Test
    public void discardedSignMustReachTheReassembledInterval() {
        String signed = "return Duration.ofSeconds(seconds);";
        assertThat(sign("", signed)).hasSize(1);
        assertThat(sign("", "double toSave = seconds; return new PGInterval(0,0,0,0,0,toSave);")).hasSize(1);
        assertThat(sign("", "if (input.toSecondsPart() < 0) { seconds = input.toSecondsPart(); } " + signed))
                .isEmpty();
        assertThat(sign("if (input.isNegative()) { return input; }", signed)).isEmpty();
        assertThat(sign("input = input.abs();", signed)).isEmpty();
        assertThat(sign("", "return Duration.ofSeconds(30);")).isEmpty();
        assertThat(sign("", "seconds = input.toSecondsPart(); " + signed)).isEmpty();
        assertThat(sign("", "return new PGInterval(0,0,0,0,0,input.toSecondsPart());")).isEmpty();
    }

    private List<Violation> units(String body) {
        return new IncompatibleTimeUnitsRule().checkContext(sample(UNIT.formatted(body)));
    }

    private List<Violation> sign(String prefix, String suffix) {
        return new DroppedDurationSignRule().checkContext(sample(SIGN.formatted(prefix, suffix)));
    }
}
