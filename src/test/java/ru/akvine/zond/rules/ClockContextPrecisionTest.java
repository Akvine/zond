package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.datetime.LocalDateTimeNowRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class ClockContextPrecisionTest {
    private final LocalDateTimeNowRule rule = new LocalDateTimeNowRule();

    @Test
    public void distinguishesTestClocksFromTimestampsStoredInProduction() {
        String code = "class Base { LocalDateTime started = LocalDateTime.now(); }";
        Violation test = RuleTests.check(rule, Path.of("src/test/java/Base.java"), code).getFirst();
        assertThat(test.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
        assertThat(test.message()).contains("фиксированное время");
        Violation stored = RuleTests.check(rule, Path.of("src/main/java/Base.java"), code).getFirst();
        assertThat(stored.confidenceOrDefault()).isEqualTo(Confidence.PROBABLE);
    }

    @Test
    public void addingZoneAfterReadingLocalClockIsDifferentFromFormatting() {
        Violation finding = RuleTests.check(rule, """
                class Dates {
                    public Instant now() { return LocalDateTime.now().atZone(ZoneId.systemDefault()).toInstant(); }
                }
                """).getFirst();
        assertThat(finding.message()).contains("смещение").doesNotContain("текст");
        assertThat(finding.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
    }

    @Test
    public void acceptsBothKnownApisAndIgnoresUnrelatedTypesAndVariables() {
        assertThat(RuleTests.lines(rule, "class Dates { Object x = org.joda.time.LocalDateTime.now(); }"))
                .containsExactly(1);
        assertThat(RuleTests.lines(rule, "import app.LocalDateTime; class Dates { Object x = LocalDateTime.now(); }"))
                .isEmpty();
        assertThat(RuleTests.lines(rule, "class Dates { Clock LocalDateTime; Object x = LocalDateTime.now(); }"))
                .isEmpty();
    }
}
