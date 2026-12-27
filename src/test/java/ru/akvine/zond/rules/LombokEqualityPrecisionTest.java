package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.EqualsInstanceofInHierarchyRule;

public class LombokEqualityPrecisionTest {
    private static final String CASE = """
            package %s;
            import lombok.Data;
            import lombok.ToString;
            @Data class Base { String id; }
            @Data @ToString(callSuper = true) class Child extends Base { int number; }
            class Index { java.util.Map<Child, String> items; }
            """;

    @Test
    public void inheritsConfigurationPerDirectoryAndRespectsResets(@TempDir Path root) {
        ProjectFixture app = new ProjectFixture(root)
                .write("lombok.config", "lombok.equalsAndHashCode.callSuper = call\n")
                .source("alpha/Value.java", CASE.formatted("alpha"))
                .write("beta/lombok.config", "config.stopBubbling = true\n")
                .source("beta/Value.java", CASE.formatted("beta"))
                .write("gamma/lombok.config", "clear lombok.equalsAndHashCode.callSuper\n")
                .source("gamma/Value.java", CASE.formatted("gamma"))
                .write("delta/lombok.config", "lombok.equalsAndHashCode.callSuper = skip\n")
                .source("delta/Value.java", CASE.formatted("delta"));
        assertThat(app.check(new EqualsInstanceofInHierarchyRule())).extracting(issue -> issue.file().getName(0).toString())
                .containsExactlyInAnyOrder("beta", "gamma", "delta");
    }

    @Test
    public void followsAnImportedLombokFileButNotAnExternalPath(@TempDir Path root) {
        ProjectFixture app = new ProjectFixture(root)
                .write("config/lombok.config", "lombok.equalsAndHashCode.callSuper=call\n")
                .write("foo/lombok.config", "import ../config/lombok.config\n")
                .source("foo/Value.java", CASE.formatted("foo"))
                .write("bar/lombok.config", "import ../../unknown/lombok.config\n")
                .source("bar/Value.java", CASE.formatted("bar"));
        assertThat(app.check(new EqualsInstanceofInHierarchyRule())).singleElement().satisfies(issue -> {
            assertThat(issue.file().startsWith("bar")).isTrue();
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
            assertThat(issue.message()).contains("lombok.config");
        });
    }

    @Test
    public void explicitMethodsPreventLombokFromGeneratingThePair() {
        List<Violation> issues = scan("""
                @Data class Base { String id; }
                @Data class Digest extends Base { int amount; public int hashCode() { return 1; } }
                @Data class Choice extends Base { int number; public boolean equals(Choice c) { return false; } }
                """);
        assertThat(issues).hasSize(2).allSatisfy(issue ->
                assertThat(issue.message()).doesNotContain("Lombok пишет").contains("наследует", "equals"));
    }

    @Test
    public void customAnnotationsCannotCauseGeneratedEquality() {
        assertThat(scan("""
                import sample.Data;
                @Data class Base { String id; }
                @Data class Child extends Base { int code; }
                """)).isEmpty();
    }

    @Test
    public void ignoresGeneratedTraceMetadataOnlyUnlessThereIsAComparison() {
        String generated = """
                @Data class Envelope {
                    private final String traceId = java.util.UUID.randomUUID().toString();
                    private final int code = 200;
                }
                @Data @ToString(callSuper = true) class Payload extends Envelope { String value; }
                """;
        assertThat(scan(generated)).isEmpty();
        EqualsInstanceofInHierarchyRule verbose = new EqualsInstanceofInHierarchyRule();
        verbose.setSettings(new RuleSettings(new MockEnvironment()
                .withProperty("zond.rule.jr-356.include-trace-metadata", "1")));
        assertThat(RuleTests.check(verbose, generated)).singleElement().satisfies(issue ->
                assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.INFO));
        assertThat(scan(generated + "class Index { java.util.Set<Payload> rows; }"))
                .singleElement().satisfies(issue -> assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.MINOR));
        assertThat(scan(generated.replace("traceId", "invoiceId"))).hasSize(1);
        assertThat(scan(generated.replace("final int code", "int code"))).hasSize(1);
        assertThat(scan(generated.replace("final String", "String"))).hasSize(1);
        assertThat(scan(generated.replace("private final int code = 200;", "public String getTraceId(){return custom();}")))
                .hasSize(1);
    }

    private List<Violation> scan(String code) {
        return RuleTests.check(new EqualsInstanceofInHierarchyRule(), code);
    }
}
