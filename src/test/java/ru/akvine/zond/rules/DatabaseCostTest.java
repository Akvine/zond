package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepeatedQueryInMethodRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class DatabaseCostTest {
    @TempDir
    public Path folder;

    private static final String READS = """
            import org.springframework.cache.annotation.Cacheable;
            interface CatalogRepository extends JpaRepository<Item, Long> {
                @Cacheable(value="items" %s)
                Item findByCode(String code);
            }
            class Catalog {
                CatalogRepository entries;
                public void lookup(String code) {
                    entries.findByCode(code);
                    entries.findByCode(code);
                }
            }
            """;

    public List<Violation> scan(String source, String config) {
        return new ProjectFixture(folder).source("Catalog.java", source)
                .write("src/main/resources/application.properties", config)
                .check(new RepeatedQueryInMethodRule());
    }

    @ParameterizedTest
    @ValueSource(strings = {", condition=\"#code.length() > 5\"", ", unless=\"#result == null\""})
    public void cacheGuardsDoNotGuaranteeAHigherHitRate(String condition) {
        assertThat(scan(READS.formatted(condition), "")).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("@Cacheable");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
    }

    @Test
    public void disabledCacheCannotHideARepeat() {
        assertThat(scan(READS.formatted(""), "spring.cache.type=none")).hasSize(1);
        assertThat(scan(READS.formatted(""), "spring.cache.type=simple")).isEmpty();
        assertThat(scan(READS.formatted(", unless=\"true\""), "")).hasSize(1);
        assertThat(scan(READS.formatted(", condition=\"false\""), "")).hasSize(1);
    }

    public List<Violation> inLoop(String operation, String config) {
        return new ProjectFixture(folder).source("Worker.java", """
                import jakarta.persistence.*;
                import org.hibernate.Session;
                import org.hibernate.StatelessSession;
                import org.springframework.transaction.annotation.Transactional;
                class Worker {
                    @Transactional
                    public void apply(EntityManager em, Session session, StatelessSession stateless, long[] ids, long key) {
                        for (long id : ids) {
                            %s
                        }
                    }
                }
                """.formatted(operation)).write("src/main/resources/application.properties", config)
                .check(new RepositoryCallInLoopRule());
    }

    @Test
    public void sessionIdentityDependsOnEvictionTheKeyAndTheKindOfSession() {
        assertThat(inLoop("em.find(Item.class, key);", "")).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("идентификаторов", "верхняя граница");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
        assertThat(inLoop("em.clear(); em.find(Item.class, key);", ""))
                .noneMatch(issue -> issue.message().contains("первичных загрузок"));
        assertThat(inLoop("session.get(Item.class, id);", "")).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("идентификаторов"));
        assertThat(inLoop("stateless.get(Item.class, key);", "")).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("StatelessSession", "первого уровня"));
    }

    @Test
    public void explicitSessionBatchingWinsOnlyWhenItReachesTheSameReceiver() {
        assertThat(inLoop("StatelessSession alias = stateless; alias.setJdbcBatchSize(12); stateless.update(new Item(id));", ""))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("ceil(N/12)"));
        String config = "spring.jpa.properties.hibernate.jdbc.batch_size=24";
        for (String operation : List.of("session.setJdbcBatchSize(0); session.persist(new Item(id));",
                "if (id > 1) { session.setJdbcBatchSize(10); } session.persist(new Item(id));",
                "session.setJdbcBatchSize(12); stateless.update(new Item(id));")) {
            assertThat(inLoop(operation, config)).singleElement().satisfies(issue ->
                    assertThat(issue.message()).doesNotContain("ceil("));
        }
    }

    @Test
    public void batchSizeIsAnEstimateOfDriverTripsRatherThanAClaimAboutStatementCount() {
        String config = "spring.jpa.properties.hibernate.jdbc.batch_size=24";
        assertThat(inLoop("em.persist(new Item(id));", config)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("ceil(N/24)", "flush");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
        assertThat(inLoop("stateless.update(new Item(id));", config)).singleElement()
                .satisfies(issue -> assertThat(issue.message()).doesNotContain("ceil(", "flush"));
    }
}
