package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.performance.LinearSearchInsteadOfMapRule;
import ru.akvine.zond.rules.performance.MissingBatchProcessingRule;
import ru.akvine.zond.rules.performance.RelationContainsInLoopRule;
import ru.akvine.zond.rules.performance.RelationSizeInLoopRule;
import ru.akvine.zond.rules.performance.StreamInLoopRule;

public class DatabaseRepetitionPrecisionTest {
    @Test
    public void dispatchesByTheDeclaredJdbcContractAndRejectsHomonyms() {
        String source = """
                class Loading {
                    public void insert(List<Row> rows, JdbcOperations sink, NamedParameterJdbcTemplate other,
                                       PreparedStatement write, Counter stats, Store jdbcTemplate, EntityManager session) {
                        for (Row row : rows) {
                            sink.update("insert into ledger values (?)", row.id());
                            other.update("insert into history values (:id)", row.parameters());
                            write.executeUpdate();
                            session.persist(row);
                            stats.executeUpdate();
                            jdbcTemplate.update(row);
                        }
                    }
                }
                """;
        MissingBatchProcessingRule rule = new MissingBatchProcessingRule();
        assertThat(RuleTests.lines(rule, source)).containsExactly(5, 6, 7, 8);
        assertThat(RuleTests.lines(rule, """
                import local.JdbcOperations;
                import local.PreparedStatement;
                import local.NamedParameterJdbcTemplate;
                import local.EntityManager;
                """ + source)).isEmpty();
    }

    @Test
    public void recognizesMappedCollectionsAcrossFilesWithoutRequiringAPersistenceImportInTheClient() {
        String entity = """
                package orders;
                import jakarta.persistence.*;
                @Entity @Getter class Warehouse {
                    @Id private Long id;
                    @OneToMany private List<Row> stock;
                    @Transient private List<Row> cachedRows;
                }
                """;
        String client = """
                package orders;
                class Overview {
                    public void display(List<Warehouse> warehouses, Row selected) {
                        for (Warehouse warehouse : warehouses) {
                            count(warehouse.getStock().size());
                            choose(warehouse.getStock().contains(selected));
                            count(warehouse.getCachedRows().size());
                        }
                    }
                }
                """;
        for (String mapping : List.of("@OneToMany", "@ElementCollection", "@ManyToMany(fetch = FetchType.LAZY)",
                "@Transient", "@Column", "@OneToMany(fetch = FetchType.EAGER)", "@local.OneToMany")) {
            Map<String, String> files = Map.of("Warehouse.java", entity.replace("@OneToMany", mapping),
                    "Overview.java", client);
            boolean lazy = mapping.equals("@OneToMany") || mapping.equals("@ElementCollection") || mapping.contains("LAZY");
            assertThat(RuleTests.project(files).stream().flatMap(file -> new RelationSizeInLoopRule().check(file).stream()))
                    .as(mapping).hasSize(lazy ? 1 : 0);
            assertThat(RuleTests.project(files).stream().flatMap(file -> new RelationContainsInLoopRule().check(file).stream()))
                    .as(mapping).hasSize(lazy ? 1 : 0);
        }
    }

    @Test
    public void separatesOrdinaryScalarGettersFromRelationsInTransactionalMethods() {
        String source = """
                @Entity @Getter class Venue {
                    @Id private long id;
                    @OneToMany(fetch = FetchType.EAGER) private List<Staff> members;
                    private String details;
                }
                class Screen {
                    @Transactional public void list(List<Venue> venues, String text) {
                        for (Venue venue : venues) {
                            show(venue.getDetails().contains(text));
                            show(venue.getMembers().size());
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new RelationSizeInLoopRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new RelationContainsInLoopRule(), source)).isEmpty();
    }

    @Test
    public void aRepeatedKeyLookupIsReportedByTheSpecificRuleOnce() {
        String code = """
                class Tags {
                    public void connect(List<Item> items, List<Tag> tags) {
                        for (Item item : items) {
                            tags.stream().filter(t -> t.id() == item.tagId()).findFirst().ifPresent(item::tag);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new StreamInLoopRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new LinearSearchInsteadOfMapRule(), code)).containsExactly(4);
    }
}
