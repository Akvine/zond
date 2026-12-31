package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.UnboundedInClauseRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class InListVolumePrecisionTest {
    public static final String SERVICE = """
            import java.util.*;
            import jakarta.persistence.EntityManager;
            import org.springframework.data.domain.*;
            import org.springframework.data.jpa.repository.*;
            import org.springframework.jdbc.core.JdbcTemplate;
            import org.springframework.jdbc.core.simple.JdbcClient;
            import org.springframework.jdbc.core.namedparam.*;
            interface ItemRepository extends JpaRepository<Item, Long> {
                @Query("select i.id from Item i") List<Long> findIds();
                @Query("select i.id from Item i") List<Long> findKeys(Pageable page);
                long countByIdNotIn(Collection<Long> ids);
                List<Item> findByIdIn(Collection<Long> ids);
                List<Item> findTop8ByOrderByIdAsc();
                default List<Item> findByOwnerIn(List<Long> input) {return List.of();}
            }
            class Service {
                private ItemRepository repo;
                private EntityManager em;
                private JdbcTemplate jdbc;
                private NamedParameterJdbcTemplate named;
                private JdbcClient client;
                public List<Long> keys() {return repo.findIds();}
                public void forward(List<Long> input, int size, boolean allowed) {
                    if (allowed) {
                        submit(input, size);
                    }
                }
                public void submit(List<Long> input, int size) {
                    repo.findByIdIn(input.stream().limit(size).toList());
                }
                public void run(int n) {
                    %s
                }
            }
            """;

    public static List<Violation> scan(String body) {
        return RuleTests.check(new UnboundedInClauseRule(), SERVICE.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "repo.findAllById(repo.findIds());",
            "repo.countByIdNotIn(keys());",
            "repo.deleteAllByIdInBatch(repo.findKeys(Pageable.unpaged()));",
            "List<Long> ids=new ArrayList<>(); keys().forEach(ids::add); repo.findByIdIn(ids);",
            "List<Long> ids=new ArrayList<>(); List<Long> alias=ids; keys().forEach(alias::add); repo.findByIdIn(ids);",
            "List<Long> ids=new ArrayList<>(); for(Long id:keys()){ids.add(id);} repo.findByIdIn(ids);",
            "List<Long> ids=keys(); List<Long> old=ids;ids=List.of();repo.findByIdIn(old);",
            "List<Long> ids=keys(); if(ids.size()>8){ids=List.of();} ids=keys();repo.findByIdIn(ids);",
            "List<Long> ids=keys(); repo.findByIdIn(ids.subList(1,ids.size()));",
            "repo.findByIdIn(keys().stream().skip(8).limit(n).toList());",
            "repo.findByIdIn(new HashSet<>(keys()));",
            "repo.findByIdIn(jdbc.queryForList(\"select id from ledger\", Long.class));",
            "repo.findByIdIn(em.createQuery(\"select i.id from Item i\", Long.class).getResultStream().toList());",
            "repo.findByIdIn(em.unwrap(org.hibernate.Session.class).createSelectionQuery(\"from Item\",Item.class)"
                    + ".list().stream().map(Item::getId).toList());",
            "forward(List.of(1L),8,true);forward(keys(),n,true);"
    })
    public void detectsGrowthAtTheActualArgument(String body) {
        assertThat(scan(body)).singleElement().satisfies(issue -> {
            assertThat(issue.confidence()).isNull();
            assertThat(new UnboundedInClauseRule().confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(issue.steps()).isEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "repo.deleteAllById(keys());",
            "repo.findByOwnerIn(keys());",
            "repo.findByIdIn(List.of(keys().getFirst()));",
            "repo.findByIdIn(repo.findKeys(PageRequest.of(0,20)));",
            "repo.findByIdIn(repo.findTop8ByOrderByIdAsc().stream().map(Item::getId).toList());",
            "List<Long> ids=keys(); if(ids.size()>8){ids=ids.subList(0,8);} repo.findByIdIn(ids);",
            "List<Long> ids=keys(); if(ids.size()>8){return;} repo.findByIdIn(ids);",
            "List<Long> ids=keys(); ids.clear(); ids.add(8L);repo.findByIdIn(ids);",
            "List<Long> ids=keys(); repo.findByIdIn(ids.subList(0,Math.min(ids.size(),8)));",
            "List<Long> ids=keys(); for(int i=0;i<ids.size();i+=8){repo.findByIdIn(ids.subList(i,Math.min(i+8,ids.size())));}",
            "List<Long> ids=keys(); ids=List.of(1L); repo.findByIdIn(ids);",
            "repo.findByIdIn(jdbc.queryForList(\"select id from ledger limit 10\",Long.class));",
            "repo.findByIdIn(em.createQuery(\"from Item\",Long.class).setMaxResults(6).getResultStream().toList());",
            "forward(keys(),8,true); forward(keys(),n,false);",
            "forward(List.of(1L),n,true); forward(keys(),8,true);"
    })
    public void distinguishesPageAndSliceLimitsFromVariableLength(String body) {
        assertThat(scan(body)).isEmpty();
    }

    @Test
    public void pathIncludesReturnAndArgumentButOmitsUnrelatedRootAndLiterals() {
        String source = SERVICE.formatted("""
                List<Long> data=keys();
                forward(data,n,true);
                """).replace("public void run(int n)", "public void unrelated(){run(2);} public void run(int n)")
                .replace("limit(size)", "skip(size)");
        UnboundedInClauseRule rule = new UnboundedInClauseRule();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(issue -> {
            assertThat(issue.steps()).extracting(Violation.Step::action).hasSize(5);
            assertThat(issue.steps().get(1).action()).contains("keys");
            assertThat(issue.steps().get(2).action()).contains("forward");
            assertThat(issue.steps().get(3).action()).contains("submit");
            assertThat(issue.steps().toString()).doesNotContain("unrelated", "run(", "select i.id");
        });
    }
}
