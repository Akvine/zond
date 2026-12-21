package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.AssertTrueEqualsRule;
import ru.akvine.zond.rules.codesmell.TryFailRule;
import ru.akvine.zond.rules.logical.IncompleteAssertionRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class AssertionSemanticsPrecisionTest {
    @Test
    public void thrownByAssertsTheFailureEvenWithoutAChainedCondition() {
        assertThrows(AssertionError.class, () -> assertThatThrownBy(() -> {}));
        String code = """
                import static org.assertj.core.api.Assertions.*;
                class Checks {
                    @Test public void run() {
                        assertThatThrownBy(() -> service.run());
                        assertThatCode(() -> service.run());
                        assertThat(data.length > 0);
                        assertThat(data).as("contents");
                        assertThat(data).as("contents").isNotEmpty();
                        values.forEach(item -> assertThat(item));
                        Function<String, Object> factory = item -> assertThat(item);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IncompleteAssertionRule(), code)).containsExactly(5, 6, 7, 9);
    }

    @Test
    public void unrelatedUserMethodsDoNotCountAsJUnit() {
        String code = """
                class Checks {
                    public void assertThat(boolean success) { verify(success); }
                    public void assertTrue(boolean success) { verify(success); }
                    public void fail() { recordFailure(); }
                    public void run(int value) {
                        assertThat(value == 1);
                        assertTrue(value == 2);
                        try { execute(); fail(); } catch (Exception e) { recover(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new IncompleteAssertionRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new AssertTrueEqualsRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new TryFailRule(), code)).isEmpty();
    }

    @Test
    public void referenceIdentityIsNotValueEquality() {
        String code = """
                class Checks {
                    @Test public void run(Object a, Object b, int i) {
                        assertTrue(a == b);
                        assertFalse(a == b);
                        assertFalse(a != b);
                        assertTrue(i != 2);
                        assertTrue(Objects.equals(a, b));
                        assertTrue(a.equals(b));
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new AssertTrueEqualsRule(), code);
        assertThat(findings).hasSize(6);
        assertThat(findings.get(0).message()).contains("assertSame");
        assertThat(findings.get(1).message()).contains("assertNotSame");
        assertThat(findings.get(2).message()).contains("assertSame");
        assertThat(findings.get(3).message()).contains("assertNotEquals");
        assertThat(findings.get(4).message()).contains("assertEquals");
        assertThat(findings.get(5).message()).contains("assertEquals");
    }

    @Test
    public void oldJUnitDependencyAndCatchingAssertionErrorAreSeparateCases() {
        String code = """
                import org.junit.Test;
                import static org.junit.Assert.*;
                class QueueTest {
                    @Test public void full() {
                        try { enqueue(); fail(); } catch (IllegalStateException expected) { assertTrue(isFull()); }
                        try { enqueue(); fail(); } catch (Throwable ignored) {}
                    }
                }
                """;
        SourceFile test = RuleTests.parse(Path.of("QueueTest.java"), code);
        List<Violation> old = forVersion(test, "4.11");
        assertThat(old).extracting(Violation::errorLevel).containsExactly(ErrorLevel.INFO, ErrorLevel.MAJOR);
        assertThat(old.getFirst().confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(old.getFirst().message()).contains("нет assertThrows");
        assertThat(old.getLast().message()).contains("AssertionError");
        List<Violation> recent = forVersion(test, "4.13.2");
        assertThat(recent).extracting(Violation::errorLevel).containsExactly(ErrorLevel.MINOR, ErrorLevel.MAJOR);
        assertThat(recent.getFirst().message()).doesNotContain("нет assertThrows");
    }

    private List<Violation> forVersion(SourceFile test, String version) {
        String content = """
                <project>
                    <dependencies>
                        <dependency>
                            <groupId>junit</groupId>
                            <artifactId>junit</artifactId>
                            <version>%s</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>
                </project>
                """.formatted(version);
        TextFile pom = new TextFile(Path.of("pom.xml"), content.lines().toList(), TextFileType.POM);
        ScanContext context = new ScanContext(Path.of("."), List.of(test), List.of(), List.of(pom));
        return new TryFailRule().checkContext(context);
    }
}
