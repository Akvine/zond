package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ExternalMethodCallersTest {

    @TempDir
    private Path dir;

    @Test
    public void publicEntryCanReachPrivateHelpersThroughSeveralCallsAndRecursion() {
        List<Violation> issues = scan("public", "new Api();");
        assertThat(issues).hasSize(3).extracting(Violation::confidenceOrDefault)
                .containsOnly(Confidence.SUSPICION);
        assertThat(issues).filteredOn(issue -> issue.line() > 2)
                .hasSize(2).extracting(Violation::message).allMatch(message ->
                        message.contains("API") && !message.contains("только из неиспользуемого кода"));
    }

    @Test
    public void protectedExtensionCanReachPrivateHelpers() {
        assertThat(scan("protected", "new Api();")).hasSize(3)
                .extracting(Violation::confidenceOrDefault).containsOnly(Confidence.SUSPICION);
    }

    @Test
    public void packagePrivateRootDoesNotExcuseAnIsolatedCycle() {
        assertThat(scan("", "new Api();")).hasSize(3)
                .extracting(Violation::confidenceOrDefault).containsOnly(Confidence.PROBABLE);
    }

    @Test
    public void actualEntryRemovesAllThreeCandidates() {
        assertThat(scan("public", "new Api().process(4);")).isEmpty();
    }

    @Test
    public void workInTheApplicationModuleKeepsItsOwnConfidence() {
        List<Violation> issues = scan("public", "new Api();", "app");
        assertThat(issues).hasSize(3).extracting(Violation::confidenceOrDefault).containsOnly(Confidence.PROBABLE);
    }

    private List<Violation> scan(String visibility, String use) {
        return scan(visibility, use, "core");
    }

    private List<Violation> scan(String visibility, String use, String apiModule) {
        SourceFile api = RuleTests.parse(dir.resolve(apiModule + "/src/main/java/Api.java"), """
                public class Api {
                    %s int process(int n) { return step(n); }
                    private int step(int n) { return finishStep(n - 1); }
                    private int finishStep(int n) { return n > 0 ? step(n) : n; }
                }
                """.formatted(visibility));
        SourceFile main = RuleTests.parse(dir.resolve("app/src/main/java/Main.java"), """
                public class Main {
                    public static void main(String[] args) { %s }
                }
                """.formatted(use));
        return new UnusedMethodRule().checkProject(List.of(api, main));
    }
}
