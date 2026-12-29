package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class BatchQueryPrecisionTest {
    private static final String JPA = """
            import java.util.*;
            import jakarta.persistence.*;
            class Purchases {
                private EntityManager em;
                public void load(List<Long> ids) {
                    for (int i=0; i<ids.size(); i+=16) {
                        List<Long> part = ids.subList(i, Math.min(i+16, ids.size()));
                        %s
                    }
                }
            }
            """;

    public List<Violation> scan(String source) {
        return RuleTests.checkProject(new RepositoryCallInLoopRule(), Map.of("Purchases.java", source));
    }

    @ParameterizedTest
    @ValueSource(strings = {"in :keys", "IN (:keys)", "in ( /* note */ :keys )"})
    public void actualNamedBindingControlsWhetherTheQueryConsumesTheBatch(String predicate) {
        String query = "em.createQuery(\"from Item i where i.id " + predicate + "\")";
        String direct = query + ".setParameter(\"keys\", List.copyOf(part)).getResultList();";
        assertThat(scan(JPA.formatted(direct))).isEmpty();
        assertThat(scan(JPA.formatted(direct.replace("copyOf(part)", "copyOf(ids)")))).hasSize(1);
        assertThat(scan(JPA.formatted(direct.replace("\"keys\"", "\"keyS\"")))).hasSize(1);
        String local = "Query q = " + query + "; q.setParameter(\"keys\", part); q.getResultList();";
        assertThat(scan(JPA.formatted(local))).isEmpty();
        assertThat(scan(JPA.formatted(local.replace("q.getResult", "q.setParameter(\"keys\",ids); q.getResult")))).hasSize(1);
        assertThat(scan(JPA.formatted(local.replace("q.getResult", "mutate(q); q.getResult")))).hasSize(1);
    }

    @Test
    public void positionalBindingAndLastWriteAreRespected() {
        String query = "em.createQuery(\"from Item i where i.id in (?1)\")"
                + ".setParameter(1, ids).setParameter(1, part).getResultList();";
        assertThat(scan(JPA.formatted(query))).isEmpty();
        assertThat(scan(JPA.formatted(query.replace("1, part", "1, ids")))).hasSize(1);
        assertThat(scan(JPA.formatted(query.replace("in (?1)", "not in (?1)")))).hasSize(1);
        assertThat(scan(JPA.formatted(query.replace("in (?1)", "= ?1 /* in (?1) */")))).hasSize(1);
        assertThat(scan(JPA.formatted(query.replace("in (?1)", "= 'in (?1)'")))).hasSize(1);
    }

    @Test
    public void aCustomQueryMustRetainItsPredicateAndNotIssueAQueryPerRow() {
        String service = """
                import java.util.*;
                record Restriction(String column, List<Long> values) {}
                class Predicates {
                    public static Restriction in(String column, List<Long> items) {
                        return new Restriction(column, items);
                    }
                }
                class Search {
                    private final OrderRepository repository;
                    private Restriction condition;
                    public Search(OrderRepository repository) { this.repository=repository; }
                    public Search where(Restriction filter) { this.condition = filter; return this; }
                    public List<Order> list() { return repository.findAllById(condition.values()); }
                }
                class Purchases {
                    private OrderRepository repository;
                    public void fetchAll(List<Long> ids) {
                        for (int i=0; i<ids.size(); i+=16) {
                            List<Long> part = ids.subList(i, Math.min(ids.size(), i+16));
                            new Search(repository).where(Predicates.in("key", part)).list();
                        }
                    }
                    public void groups(List<List<Long>> sets) {
                        for (List<Long> ids : sets) { fetchAll(ids); }
                    }
                }
                """;
        assertThat(scan(service)).isEmpty();
        assertThat(scan(service.replace("\"key\", part", "\"key\", ids"))).hasSize(2);
        assertThat(scan(service.replace("this.condition = filter;", ""))).hasSize(2);
        assertThat(scan(service.replace("return repository.findAllById",
                "for (Long value : condition.values()) {repository.findById(value);} return repository.findAllById")))
                .extracting(Violation::line).contains(13, 20);
    }
}
