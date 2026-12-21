package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.EntityWithoutVersionRule;
import ru.akvine.zond.rules.logical.EntityEqualsWithRelationsRule;
import ru.akvine.zond.rules.logical.EntityToStringWithRelationsRule;
import ru.akvine.zond.rules.logical.EntityWithDataRule;
import ru.akvine.zond.rules.logical.EntityWithoutIdRule;
import ru.akvine.zond.rules.logical.EnumeratedOrdinalRule;
import ru.akvine.zond.rules.performance.EagerFetchRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class EntityMappingContextPrecisionTest {
    @Test
    public void lombokSupportsArraySingleValueIncludesAndExplicitSelection() {
        String code = """
                @Entity
                @EqualsAndHashCode(exclude = {"owner", "secret"})
                @ToString(exclude = "owner")
                class Credentials {
                    @ManyToOne private User owner;
                    private String secret;
                }
                @Entity
                @EqualsAndHashCode(onlyExplicitlyIncluded = true)
                @ToString(of = {"id", "team"})
                class Membership {
                    @Id private long id;
                    @EqualsAndHashCode.Include @ManyToOne private User owner;
                    @ManyToOne private Team team;
                }
                """;
        List<Violation> equality = RuleTests.check(new EntityEqualsWithRelationsRule(), code);
        assertThat(equality).singleElement().satisfies(item -> {
            assertThat(item.line()).isEqualTo(9);
            assertThat(item.message()).contains("(owner)").doesNotContain("team");
        });
        assertThat(RuleTests.check(new EntityToStringWithRelationsRule(), code)).singleElement()
                .extracting(Violation::message).asString().contains("(team)").doesNotContain("owner");
    }

    @Test
    public void dataDistinguishesRelationAccessFromMutableScalarHash() {
        String code = """
                @Data @Entity @ToString(exclude = "owner")
                class Link {
                    @ManyToOne private User owner;
                }
                @Data @Entity @EqualsAndHashCode(exclude = "owner")
                class Entry {
                    @ManyToOne @ToString.Exclude private User owner;
                    private String value;
                }
                @Data @Entity class Managed {
                    @ManyToOne private User owner;
                    public int hashCode() { return 1; }
                    public boolean equals(Object other) { return this == other; }
                    public String toString() { return "managed"; }
                }
                """;
        List<Violation> reports = RuleTests.check(new EntityWithDataRule(), code);
        assertThat(reports).hasSize(2);
        assertThat(reports.getFirst().message()).contains("equals/hashCode", "(owner)").doesNotContain("toString");
        assertThat(reports.getLast().message()).contains("HashSet").doesNotContain("owner", "рекурсия");
        assertThat(reports.getLast().confidence()).isEqualTo(Confidence.SUSPICION);
    }

    @Test
    public void manualMethodsRespectLocalNamesAndGetters() {
        String code = """
                @Entity class Item {
                    @ManyToOne private User owner;
                    public String toString() { String owner = "local"; return owner; }
                    public String toString(User owner) { return owner.getName(); }
                    @OneToOne public Team getTeam() { return lookup(); }
                    public int hashCode() { return getTeam().hashCode(); }
                }
                """;
        assertThat(RuleTests.lines(new EntityToStringWithRelationsRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new EntityEqualsWithRelationsRule(), code)).containsExactly(6);
    }

    @Test
    public void malformedModelsMustOnlyAppearInExpectedFailures() {
        String code = """
                class MapperTest {
                    @Entity static class NoId {}
                    @Entity static class Broken {}
                    @Entity static class Mixed {}
                    @Test public void rejected() {
                        assertThatThrownBy(() -> registry.get(NoId.class)).hasMessageContaining("id");
                        assertThrows(IllegalArgumentException.class, () -> registry.get(Broken.class));
                        assertThatThrownBy(() -> registry.get(Mixed.class));
                        registry.get(Mixed.class);
                    }
                }
                """;
        assertThat(RuleTests.lines(new EntityWithoutIdRule(), code)).containsExactly(4);
        assertThat(RuleTests.lines(new EntityWithoutVersionRule(), code)).containsExactly(4);
        assertThat(RuleTests.lines(new EntityWithoutIdRule(), code.replace("@Test ", ""))).containsExactly(2, 3, 4);
    }

    @Test
    public void testModelsRetainExplicitMappingInformationWithoutPredictingProductionQueries() {
        Path fixture = Path.of("src/test/java/example/Article.java");
        String code = """
                @Entity class Article {
                    @Id long id;
                    @Enumerated() Status status;
                    @ManyToOne User owner;
                }
                """;
        assertThat(RuleTests.check(new EagerFetchRule(), fixture, code)).singleElement()
                .satisfies(report -> assertThat(report.message()).contains("тестовая модель"));
        assertThat(RuleTests.check(new EnumeratedOrdinalRule(), fixture, code)).singleElement()
                .satisfies(report -> assertThat(report.confidence()).isEqualTo(Confidence.SUSPICION));
        assertThat(RuleTests.check(new EntityWithoutVersionRule(), fixture, code)).singleElement()
                .satisfies(report -> assertThat(report.message()).contains("Тестовая модель"));
        assertThat(RuleTests.lines(new EntityWithoutVersionRule(), "@org.hibernate.annotations.Immutable " + code))
                .isEmpty();
        assertThat(RuleTests.lines(new EntityWithoutVersionRule(), "@custom.Immutable " + code)).containsExactly(1);
    }
}
