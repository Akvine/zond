package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.SyntheticConstructorAccessRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class LegacyConstructorAccessAccuracyTest {
    private static final String REQUEST = """
            class Request {
                private Request(Builder builder) {}
                public static class Builder {
                    public Request build() { return new Request(this); }
                }
            }
            """;

    @Test
    public void checksJavaEightPrivateAccessAndAllowsAnAccessibleConstructor() {
        TextFile pom = pom("app/pom.xml", "<maven.compiler.target>1.8</maven.compiler.target>");
        SyntheticConstructorAccessRule rule = new SyntheticConstructorAccessRule();
        assertThat(check(rule, REQUEST, pom)).containsExactly(2);
        assertThat(check(rule, REQUEST.replace("private Request", "protected Request"), pom)).isEmpty();
    }

    @Test
    public void respectsCurrentModuleAndAbstainsWhenTargetIsUnknown() {
        SyntheticConstructorAccessRule rule = new SyntheticConstructorAccessRule();
        TextFile root = pom("pom.xml", "<maven.compiler.release>8</maven.compiler.release>");
        assertThat(check(rule, REQUEST)).isEmpty();
        assertThat(check(rule, REQUEST, root, pom("app/pom.xml", "<release>11</release>"))).isEmpty();
        assertThat(check(rule, REQUEST, pom("app/pom.xml", "<!-- <release>8</release> -->"))).isEmpty();
        assertThat(check(rule, REQUEST, pom("other/pom.xml", "<target>8</target>"))).isEmpty();
        assertThat(check(rule, REQUEST, pom("app/pom.xml", "<source>8</source>"))).isEmpty();
        assertThat(check(rule, REQUEST, pom("app/pom.xml", "<target>8</target><release>17</release>"))).isEmpty();
    }

    @Test
    public void recognizesGradleTargetsAndExplicitConfiguration() {
        SyntheticConstructorAccessRule rule = new SyntheticConstructorAccessRule();
        TextFile gradle = new TextFile(Path.of("app/build.gradle"), List.of(
                "targetCompatibility = JavaVersion.VERSION_1_8", "// options.release = 21"), TextFileType.GRADLE);
        assertThat(check(rule, REQUEST, gradle)).containsExactly(2);
        rule.setSettings(RuleSettings.of(Map.of("jr-697.target-release", "21")));
        assertThat(check(rule, REQUEST, gradle)).isEmpty();
        rule.setSettings(RuleSettings.of(Map.of("jr-697.target-release", "8")));
        assertThat(check(rule, REQUEST)).containsExactly(2);
    }

    @Test
    public void unresolvedChildBuildDoesNotInheritAnUnrelatedParentTarget() {
        SyntheticConstructorAccessRule rule = new SyntheticConstructorAccessRule();
        TextFile root = pom("pom.xml", "<maven.compiler.target>1.8</maven.compiler.target>");
        String unknown = "<maven.compiler.release>${jdk}</maven.compiler.release>";
        assertThat(check(rule, REQUEST, root, pom("app/pom.xml", unknown))).isEmpty();
        assertThat(check(rule, REQUEST, root, pom("app/pom.xml", unknown + "<target>8</target>"))).isEmpty();
        TextFile independent = new TextFile(Path.of("app/build.gradle.kts"), List.of(
                "java.toolchain.languageVersion.set(JavaLanguageVersion.of(17))"), TextFileType.GRADLE);
        assertThat(check(rule, REQUEST, root, independent)).isEmpty();
        TextFile conflicting = new TextFile(Path.of("app/build.gradle"), List.of(
                "targetCompatibility = 8", "options.release.set(version)"), TextFileType.GRADLE);
        assertThat(check(rule, REQUEST, root, conflicting)).isEmpty();
        TextFile known = new TextFile(Path.of("app/build.gradle.kts"), List.of(
                "options.release.set(8)"), TextFileType.GRADLE);
        assertThat(check(rule, REQUEST, known)).containsExactly(2);
    }

    @Test
    public void ignoresNonNestedCallsAmbiguousOverloadsAndDuplicateNames() {
        SyntheticConstructorAccessRule rule = new SyntheticConstructorAccessRule();
        TextFile pom = pom("pom.xml", "<release>8</release>");
        assertThat(check(rule, """
                class Request {
                    private Request() {}
                    public static Request create() { return new Request(); }
                }
                """, pom)).isEmpty();
        String overloaded = REQUEST.replace("private Request(Builder builder)",
                "public Request(Object obj) {} private Request(Builder builder)");
        assertThat(check(rule, overloaded, pom)).isEmpty();
        String duplicate = REQUEST + "class Other { public static class Request {} }";
        assertThat(check(rule, duplicate, pom)).isEmpty();
    }

    public TextFile pom(String path, String content) {
        return new TextFile(Path.of(path), List.of(content), TextFileType.POM);
    }

    public List<Integer> check(SyntheticConstructorAccessRule rule, String source, TextFile... files) {
        SourceFile input = RuleTests.parse(Path.of("app/src/Request.java"), source);
        ScanContext context = new ScanContext(Path.of("."), List.of(input), List.of(), List.of(files));
        return rule.checkContext(context).stream().map(Violation::line).toList();
    }
}
