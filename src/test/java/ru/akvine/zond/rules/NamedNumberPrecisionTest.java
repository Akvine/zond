package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.MagicNumberRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class NamedNumberPrecisionTest {
    private final MagicNumberRule rule = new MagicNumberRule();

    @Test
    public void onlyDirectFieldDefaultsInConstructorsHaveNames() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "src/main/java/Layout.java", "class Layout { protected int left; }",
                "src/main/java/Page.java", """
                        class Page extends Layout {
                            int width;
                            int height;
                            Page(int height) {
                                left = 173;
                                this.width = (-25);
                                this.height = height * 13;
                                height = 88;
                                if (height > 98) {
                                    this.width = 120;
                                }
                                this.width += 33;
                            }
                            public void mutate() { left = 41; }
                        }
                        """));
        assertThat(files.stream().flatMap(source -> rule.check(source).stream()))
                .extracting(Violation::line).containsExactly(7, 8, 9, 10, 12, 14);
    }

    @Test
    public void onlyRecognizesFreshConfigurationReturnedByTheFactory() {
        assertThat(RuleTests.lines(rule, """
                class Config {
                    int limit;
                    long waitMs;
                    public static Config defaults() {
                        Config config = new Config();
                        config.limit = 25;
                        config.waitMs = 1000L;
                        return config;
                    }
                    public static Config mutate(Config config) {
                        config.limit = 42;
                        return config;
                    }
                    public static Config other() {
                        Config config = new Config();
                        config.limit = 55;
                        return new Config();
                    }
                    public static Config repeated() {
                        Config config = new Config();
                        config.limit = 35;
                        config.limit = 36;
                        return config;
                    }
                }
                """)).containsExactly(11, 16, 21, 22);
    }

    @Test
    public void distinguishesEveryUseOfTheSameValueInAnExpression() {
        assertThat(RuleTests.check(rule, "class Grid { int square() { return 73 * 73; } }"))
                .extracting(Violation::message).hasSize(2).doesNotHaveDuplicates()
                .allMatch(message -> message.contains("73") && message.contains("столбец"));
    }

    @Test
    public void onlySkipsInheritedFixturesInTheTestSourceSet() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "src/test/java/Base.java", "@SpringBootTest class Base {}",
                "src/test/java/Fixture.java", "class Fixture extends Base { int id() { return 77; } }",
                "src/test/java/Helper.java", "class Helper { int id() { return 42; } }"));
        assertThat(files.stream().flatMap(source -> rule.check(source).stream()))
                .extracting(finding -> finding.file().getFileName().toString()).containsExactly("Helper.java");
    }
}
