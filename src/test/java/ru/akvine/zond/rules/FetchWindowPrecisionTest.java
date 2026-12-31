package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.FetchJoinWithPaginationRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.JpaFetchFixtures.service;

public class FetchWindowPrecisionTest {
    private static final String METHOD = "public List<Ledger> report(Pageable page);";
    private static final String ACTIVE = "return repo.report(PageRequest.of(0,size));";
    private static final String TEXT = "select e from Entry e left join fetch e.detail order by e.id";

    public static List<Violation> scan(String declaration, String action) {
        return RuleTests.check(new FetchJoinWithPaginationRule(), service(declaration, action));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@Query(\"select e from Entry e left join fetch e.detail\")",
            "@Query(\"select e from Entry e join fetch e.status s left join fetch s.history\")",
            "@Query(\"select e from Entry e left outer join fetch e.team\")",
            "@Query(\"select e from Entry e join fetch e.info\")",
            "@EntityGraph(attributePaths={\"status.history\"})",
            "@EntityGraph(value=\"Entry.full\")"
    })
    public void readsMappingInsteadOfGuessingByPluralName(String annotation) {
        assertThat(scan(annotation + METHOD, ACTIVE)).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("страниц");
            assertThat(finding.confidence()).isNull();
        });
        String unpaged = "Pageable all=Pageable.unpaged(); Pageable page=all; return repo.report(page);";
        assertThat(scan(annotation + METHOD, unpaged)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@Query(\"select e from Entry e join fetch e.status\")",
            "@Query(\"select e from Entry e left join e.detail d where d.cost>12\")",
            "@Query(value=\"select e from Entry e join fetch e.detail\",nativeQuery=true)",
            "@Query(\"select e from Entry e where 'join fetch e.detail' = 'other'\")",
            "@EntityGraph(attributePaths={\"previews\"})",
            "@EntityGraph(value=\"Entry.head\")"
    })
    public void ignoresNonCollectionAndUnrelatedJoins(String annotation) {
        assertThat(scan(annotation + METHOD, ACTIVE)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ".setFirstResult(12)", ".setMaxResults(size)", ".setMaxResults(4+4)",
            ".setFirstResult(0).setMaxResults(10)", ".setHint(\"org.hibernate.fetchSize\",2).setMaxResults(8)"
    })
    public void followsJpqlBuilderAndQueryAliasToExecution(String limit) {
        String body = """
                StringBuilder jpql = new StringBuilder("select e from Entry e");
                jpql.append(" left join fetch e.detail");
                TypedQuery<Ledger> query = em.createQuery(jpql.toString(), Ledger.class);
                TypedQuery<Ledger> alias = query;
                alias%s;
                return query.getResultList();
                """.formatted(limit);
        FetchJoinWithPaginationRule rule = new FetchJoinWithPaginationRule();
        assertThat(RuleTests.check(rule, service("", body))).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("detail");
            assertThat(finding.steps()).isNullOrEmpty();
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, service("", body))).singleElement()
                .satisfies(finding -> assertThat(finding.steps()).hasSize(3));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return q.setHint(\"org.hibernate.fetchSize\",8).getResultList();",
            "return q.setFirstResult(0).getResultList();",
            "return q.setMaxResults(0).getResultList();",
            "q.getResultList(); q.setMaxResults(10); return null;",
            "q.setMaxResults(10); return null;",
            "q=em.createQuery(\"select e from Entry e\",Ledger.class);return q.setMaxResults(8).getResultList();",
            "em.createQuery(\"select e from Entry e\").setMaxResults(3);return q.getResultList();"
    })
    public void onlyAppliesOptionsInForceOnTheExecutedQuery(String code) {
        String setup = "TypedQuery<Ledger> q=em.createQuery(\"" + TEXT + "\",Ledger.class);";
        assertThat(scan("", setup + code)).isEmpty();
    }

    @Test
    public void observesReplacementOfTheActiveFetchGraph() {
        String setup = """
                TypedQuery<Ledger> query=em.createQuery("select e from Entry e",Ledger.class);
                query.setHint("jakarta.persistence.fetchgraph",em.getEntityGraph("Entry.full"));
                """;
        String read = "return query.setMaxResults(7).getResultList();";
        assertThat(scan("", setup + read)).hasSize(1);
        String reset = "query.setHint(\"jakarta.persistence.fetchgraph\",em.getEntityGraph(\"Entry.head\"));";
        assertThat(scan("", setup + reset + read)).isEmpty();
    }

    @Test
    public void associatesCriteriaRootWithTheCorrectQuery() {
        String setup = """
                CriteriaBuilder cb=em.getCriteriaBuilder();
                CriteriaQuery<Ledger> view=cb.createQuery(Ledger.class);
                CriteriaQuery<Ledger> other=cb.createQuery(Ledger.class);
                Root<Ledger> root=view.from(Ledger.class);
                Root<Ledger> another=other.from(Ledger.class);
                Fetch<Ledger,Account> ref=root.fetch("status");
                ref.fetch("history",JoinType.LEFT);
                """;
        String read = "return em.createQuery(view).setMaxResults(5).getResultList();";
        assertThat(scan("", setup + read)).hasSize(1);
        assertThat(scan("", setup + read.replace("view", "other"))).isEmpty();
    }

    @Test
    public void followsSpecificationThroughGenericExecutorAndSeparateCountSpecification() {
        String setup = JpaFetchFixtures.MODEL + """
                interface Custom<T> extends JpaSpecificationExecutor<T> {}
                interface Audit extends Custom<Ledger> {}
                class Reports {
                    public Object query(Audit repo, Pageable page) {
                        Specification<Ledger> graph=(r,q,b)->{r.fetch("detail"); return b.conjunction();};
                        Specification<Ledger> filter=(r,q,b)->b.conjunction();
                        return repo.findAll(graph,filter,page);
                    }
                }
                """;
        assertThat(RuleTests.check(new FetchJoinWithPaginationRule(), setup)).hasSize(1);
        assertThat(RuleTests.check(new FetchJoinWithPaginationRule(), setup.replace("graph,filter", "filter,graph")))
                .isEmpty();
        String direct = setup.replace("Audit repo", "JpaSpecificationExecutor<Ledger> repo");
        assertThat(RuleTests.check(new FetchJoinWithPaginationRule(), direct)).hasSize(1);
        assertThat(RuleTests.check(new FetchJoinWithPaginationRule(), direct.replace("r.fetch", "r.join"))).isEmpty();
    }

    @Test
    public void reportsExternalPluralOnlyAsSuspicionAndDoesNotEchoInvalidAttributes() {
        String repository = """
                interface Orders extends JpaRepository<Order,Long> {
                    @EntityGraph(attributePaths="items")
                    public Page<Order> findAll(Pageable page);
                }
                """;
        assertThat(RuleTests.check(new FetchJoinWithPaginationRule(), repository)).singleElement()
                .satisfies(finding -> assertThat(finding.confidence()).isEqualTo(Confidence.SUSPICION));
        assertThat(RuleTests.check(new FetchJoinWithPaginationRule(), repository.replace("items", "user@example.org;s")))
                .isEmpty();
    }
}
