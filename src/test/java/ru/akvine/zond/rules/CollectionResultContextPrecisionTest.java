package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.DuplicateCodeRule;
import ru.akvine.zond.rules.codesmell.NestedTernaryRule;
import ru.akvine.zond.rules.logical.NullInsteadOfEmptyCollectionRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class CollectionResultContextPrecisionTest {
    @Test
    public void identifiersOfDuplicateCopiesIncludePackageAndLineAndHashesAreVerified() {
        String example = """
                package %s;
                class Reader {
                    String read() {
                        lock();
                        try {
                            verify();
                            refresh();
                            String value = "%s";
                            return value;
                        } finally {
                            release();
                        }
                    }
                }
                """;
        List<Violation> found = RuleTests.checkProject(new DuplicateCodeRule(), Map.of(
                "left/Reader.java", example.formatted("left", "Aa"),
                "right/Reader.java", example.formatted("right", "Aa"),
                "other/Reader.java", example.formatted("other", "BB")));
        assertThat(found).singleElement().extracting(Violation::message).asString()
                .contains("left.Reader.read:3", "right.Reader.read:3").doesNotContain("other.Reader");
    }

    @Test
    public void ternaryInMapperHasItsOwnScope() {
        assertThat(RuleTests.lines(new NestedTernaryRule(), """
                class Labels {
                    List<String> map(List<String> labels) {
                        return labels == null ? List.of() : labels.stream()
                            .map(x -> x != null ? x : "unknown").toList();
                    }
                    int choose(int n) { return n < 0 ? -1 : (n == 0 ? 0 : 1); }
                    List<String> mapNested(List<String> labels) {
                        return labels == null ? List.of() : labels.stream()
                            .map(x -> x == null ? "" : x.isEmpty() ? "unknown" : x).toList();
                    }
                }
                """)).containsExactly(6, 9);
    }

    @Test
    public void nullRoundTripInJpaConverterIsDifferentFromLostValues() {
        String code = """
                import jakarta.persistence.AttributeConverter;
                @Converter class Mapper implements AttributeConverter<List<String>, String> {
                    public String convertToDatabaseColumn(List<String> values) {
                        if (CollectionUtils.isEmpty(values)) { return null; }
                        return String.join(",", values);
                    }
                    public List<String> convertToEntityAttribute(String text) {
                        if (StringUtils.isBlank(text)) { return null; }
                        if (invalid(text)) { return null; }
                        return List.of(text);
                    }
                }
                """;
        NullInsteadOfEmptyCollectionRule rule = new NullInsteadOfEmptyCollectionRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(9);
        assertThat(RuleTests.lines(rule, code.replace("return null; }\n        return String.join",
                "return \"\"; }\n        return String.join"))).containsExactly(8, 9);
    }

    @Test
    public void defaultManagersMayBeNullButOtherUsesStillNeedChecking() {
        String code = """
                import javax.net.ssl.SSLContext;
                class Sources {
                    private KeyManager[] keys() { return null; }
                    private TrustManager[] trust() { return null; }
                    void init(SSLContext context) {
                        KeyManager[] managers = keys();
                        context.init(managers, trust(), random);
                    }
                }
                """;
        NullInsteadOfEmptyCollectionRule rule = new NullInsteadOfEmptyCollectionRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("random);", "random); read(managers.length);")))
                .containsExactly(3);
        assertThat(RuleTests.lines(rule, code.replace("javax.net.ssl", "local"))).containsExactly(3, 4);
    }

    @Test
    public void schedulerIgnoresTheResultButAnExplicitCallerUsesIt() {
        String jobs = """
                class Jobs {
                    @Scheduled(cron = "x") public List<Row> execute() { return null; }
                }
                """;
        NullInsteadOfEmptyCollectionRule rule = new NullInsteadOfEmptyCollectionRule();
        assertThat(RuleTests.lines(rule, jobs)).isEmpty();
        assertThat(RuleTests.checkProject(rule, Map.of("Jobs.java", jobs,
                "Main.java", "class Main { int size(Jobs jobs) { return jobs.execute().size(); } }")))
                .extracting(Violation::line).containsExactly(2);
    }

    @Test
    public void anonymousStubInTestConfiguration() {
        String configuration = """
                @Configuration class Setup {
                    @Bean Client sample() {
                        return new Client() {
                            @Override public Map<String, String> headers() { return null; }
                        };
                    }
                }
                """;
        NullInsteadOfEmptyCollectionRule rule = new NullInsteadOfEmptyCollectionRule();
        assertThat(RuleTests.check(rule, Path.of("src/test/java/Setup.java"), configuration)).isEmpty();
        assertThat(RuleTests.check(rule, Path.of("src/main/java/Setup.java"), configuration)).hasSize(1);
        String nested = configuration
                .replace("@Override public Map<String, String> headers() { return null; }",
                        "@Override public Session session() { return new Session() { "
                                + "@Override public Set<String> flags() { return null; } }; }");
        assertThat(RuleTests.check(rule, Path.of("src/test/java/Setup.java"), nested)).isEmpty();
        assertThat(RuleTests.check(rule, Path.of("src/main/java/Setup.java"), nested)).hasSize(1);
    }
}
