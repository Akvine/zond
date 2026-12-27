package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.InvalidJUnitMethodSourceRule;
import ru.akvine.zond.rules.logical.JUnitEmptySourceTypeRule;
import ru.akvine.zond.rules.logical.JUnitLifecycleMethodRule;
import ru.akvine.zond.rules.logical.JUnitNullPrimitiveSourceRule;
import ru.akvine.zond.rules.logical.JUnitValueSourceKindsRule;
import ru.akvine.zond.rules.logical.ParameterizedTestMissingSourceRule;
import ru.akvine.zond.rules.logical.TestMethodNotRunRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class JupiterContractPrecisionTest {
    private static final String PROVIDER = """
            import org.junit.jupiter.api.*;
            import org.junit.jupiter.params.*;
            import org.junit.jupiter.params.provider.*;
            import java.util.*;
            class StockTest {
                @BeforeAll public void start() {}
                @ParameterizedTest @MethodSource("items()") public void reserve(String item) {}
                public static List<String> items() { return List.of("Oats"); }
                @ParameterizedTest @EmptySource public void remaining(Collection<String> items) {}
            }
            """;

    @Test
    public void distinguishEnginesCustomRunnerAndHomonymousAnnotation() {
        String code = """
                class OrderTest {
                    @org.junit.Test protected void legacy() {}
                    @org.junit.jupiter.api.Test protected void current() {}
                    @org.junit.Test public void fixture(String input) {}
                    @org.junit.jupiter.api.Test public void injected(TestInfo input) {}
                    @org.junit.jupiter.api.Test public int invalid() { return 7; }
                    @custom.Test private static void helper() {}
                }
                @RunWith(MyRunner.class) class CustomTest {
                    @org.junit.Test public void injected(String value) {}
                }
                """;
        assertThat(RuleTests.lines(new TestMethodNotRunRule(), code)).containsExactly(2, 4, 6);
    }

    @Test
    public void perClassCanComeFromThePlatformOrTheParentAndMethodOverrideIsLocal() {
        TextFile platform = new TextFile(Path.of("src/test/resources/junit-platform.properties"),
                List.of("junit.jupiter.testinstance.lifecycle.default = per_class"), TextFileType.JUNIT_PROPERTIES);
        assertThat(TextFileType.of(platform.path(), platform.lines())).contains(TextFileType.JUNIT_PROPERTIES);
        JUnitLifecycleMethodRule rule = new JUnitLifecycleMethodRule();
        assertThat(rule.checkContext(context(PROVIDER, platform))).isEmpty();
        assertThat(RuleTests.lines(rule, PROVIDER)).containsExactly(6);
        String local = PROVIDER.replace("class StockTest",
                "@TestInstance(TestInstance.Lifecycle.PER_METHOD) class StockTest");
        assertThat(rule.checkContext(context(local, platform))).extracting(Violation::line).containsExactly(6);
        String child = PROVIDER.replace("class StockTest",
                "@TestInstance(TestInstance.Lifecycle.PER_CLASS) class Base {} class StockTest extends Base");
        assertThat(RuleTests.lines(rule, child)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"5.8.2", "5.10.2", "6.1.3"})
    public void versionBoundariesAreSharedByGradleAndMaven(String version) {
        TextFile pom = new TextFile(Path.of("pom.xml"), List.of("""
                <project><properties><tests>%s</tests></properties><dependencies><dependency>
                <groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter-params</artifactId>
                <version>${tests}</version></dependency></dependencies></project>
                """.formatted(version)), TextFileType.POM);
        TextFile gradle = new TextFile(Path.of("build.gradle.kts"), List.of(
                "dependencies { testImplementation(\"org.junit.jupiter:junit-jupiter:" + version + "\") }"),
                TextFileType.GRADLE);
        int expected = version.equals("5.8.2") ? 1 : 0;
        for (TextFile build : List.of(pom, gradle)) {
            ScanContext context = context(PROVIDER, build);
            assertThat(new InvalidJUnitMethodSourceRule().checkContext(context)).as(build.name()).hasSize(expected);
            assertThat(new JUnitEmptySourceTypeRule().checkContext(context)).as(build.name()).hasSize(expected);
        }
    }

    @Test
    public void externalFactoriesMustBeStaticAndUnknownLibrariesRemainUnresolved() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "Inputs.java", "class Inputs { public String[] data() { return new String[]{\"ready\"}; } }",
                "OrderTest.java", """
                        import org.junit.jupiter.params.*;
                        import org.junit.jupiter.params.provider.*;
                        @TestInstance(TestInstance.Lifecycle.PER_CLASS) class OrderTest {
                            @ParameterizedTest @MethodSource("Inputs#data") public void first(String value) {}
                            @ParameterizedTest @MethodSource("external.InputsApi#load") public void next(String value) {}
                            @ParameterizedTest @MethodSource public void same(String value) {}
                            public String[] same() { return new String[1]; }
                        }
                        """));
        ScanContext context = new ScanContext(Path.of("."), files, List.of(), List.of());
        assertThat(new InvalidJUnitMethodSourceRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(4);
    }

    @Test
    public void composedAnnotationsCustomConvertersAndEmptyArraysHaveTheirOwnContracts() {
        String code = """
                import org.junit.jupiter.params.*;
                import org.junit.jupiter.params.provider.*;
                @ValueSource(ints = 12) @interface Quantity {}
                class PriceTest {
                    @ParameterizedTest @Quantity public void positive(int n) {}
                    @ParameterizedTest @DisplayName("nothing") public void absent(String n) {}
                    @ParameterizedTest @ValueSource(ints = {4}, longs = {}) public void single(int n) {}
                    @ParameterizedTest @ValueSource(ints = 1, longs = 1L) public void mixed(long n) {}
                    @ParameterizedTest @NullSource public void converted(@ConvertWith(Price.class) int n) {}
                    @ParameterizedTest @NullSource public void primitive(int n) {}
                }
                """;
        assertThat(RuleTests.lines(new ParameterizedTestMissingSourceRule(), code)).containsExactly(6);
        assertThat(RuleTests.lines(new JUnitValueSourceKindsRule(), code)).containsExactly(8);
        assertThat(RuleTests.lines(new JUnitNullPrimitiveSourceRule(), code)).containsExactly(10);
    }

    private ScanContext context(String source, TextFile settings) {
        SourceFile code = RuleTests.parse(Path.of("src/test/java/StockTest.java"), source);
        return new ScanContext(Path.of("."), List.of(code), List.of(), List.of(settings));
    }
}
