package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.FetchWithoutOwnerRule;
import ru.akvine.zond.rules.performance.FetchJoinWithPaginationRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.JpaFetchFixtures.CURRENT;
import static ru.akvine.zond.rules.JpaFetchFixtures.MODEL;
import static ru.akvine.zond.rules.JpaFetchFixtures.OLD;
import static ru.akvine.zond.rules.JpaFetchFixtures.REPOSITORY;
import static ru.akvine.zond.rules.JpaFetchFixtures.scan;
import static ru.akvine.zond.rules.JpaFetchFixtures.service;

public class FetchOwnerPrecisionTest {
    private static final String GRAPH = """
            Specification<Ledger> graph=(r,q,b)->{
                if (%s) {
                    r.fetch("detail");
                }
                return b.conjunction();
            };
            Specification<Ledger> filter=(r,q,b)->b.conjunction();
            """;
    private static final String QUERY = "select e from Entry e left join fetch e.status";
    private static final String METHOD = "public Page<Ledger> report(Pageable page);";

    public static List<Violation> check(String condition, String action) {
        return RuleTests.check(new FetchWithoutOwnerRule(), service("", GRAPH.formatted(condition) + "return repo." + action + ";"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "count(graph)", "exists(graph)", "count(filter.and(graph))",
            "exists(Specification.anyOf(filter,graph))", "count(Specification.not(graph))"
    })
    public void detectsOwnerAbsentFromAggregatedResult(String action) {
        assertThat(check("true", action)).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("fetch()");
            assertThat(finding.confidence()).isNull();
        });
        assertThat(check("false", action)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "q.getResultType()!=Long.class", "!q.getResultType().equals(Long.class)",
            "!Long.class.isAssignableFrom(q.getResultType())", "!Number.class.isAssignableFrom(q.getResultType())",
            "!Objects.equals(Long.class,q.getResultType())", "q.getResultType()==Ledger.class",
            "q.getResultType().isPrimitive()", "q.getResultType()==Long.TYPE",
            "q.getResultType().isAssignableFrom(Number.class)", "q.getResultType()==String.class"
    })
    public void distinguishesClassConstantsAndDirectionOfAssignability(String condition) {
        assertThat(check(condition, "count(graph)")).isEmpty();
        assertThat(check("!(" + condition + ")", "count(graph)")).hasSize(1);
    }

    @Test
    public void existenceUsesIntegerAndOnlyCountUsesLong() {
        assertThat(check("q.getResultType()!=Long.class", "exists(graph)")).hasSize(1);
        assertThat(check("q.getResultType()!=Integer.class", "exists(graph)")).isEmpty();
        assertThat(check("q.getResultType()!=Integer.class", "count(graph)")).hasSize(1);
    }

    @Test
    public void onlyCountSpecificationCanBreakPagedCount() {
        String page = "PageRequest.of(0,8)";
        assertThat(check("true", "findAll(graph,filter," + page + ")")).isEmpty();
        assertThat(check("true", "findAll(filter,graph," + page + ")")).singleElement()
                .satisfies(finding -> assertThat(finding.confidence()).isEqualTo(Confidence.SUSPICION));
        assertThat(check("true", "findAll(graph,Pageable.unpaged())")).isEmpty();
        assertThat(check("true", "findAll(graph)")).isEmpty();
        assertThat(check("true", "findAll(filter," + page + ")")).isEmpty();
    }

    @Test
    public void followsCapturedParameterAndDelegatedCriteriaCall() {
        String code = MODEL + REPOSITORY.formatted("") + """
                class Reports {
                    public Predicate prepare(CriteriaQuery<?> q, Root<Ledger> r, CriteriaBuilder b) {
                        if (q.getResultType()!=Integer.class) {
                            r.fetch("detail");
                        }
                        return b.conjunction();
                    }
                    public Specification<Ledger> graph(boolean full) {
                        return (r,q,b)->{
                            if (full) {
                                return prepare(q,r,b);
                            }
                            return b.conjunction();
                        };
                    }
                    public long total(LedgerRepository repo) {
                        return repo.count(graph(true));
                    }
                }
                """;
        FetchWithoutOwnerRule rule = new FetchWithoutOwnerRule();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, code)).singleElement().satisfies(finding -> assertThat(finding.steps()).hasSize(2));
        assertThat(RuleTests.check(rule, code.replace("graph(true)", "graph(false)"))).isEmpty();
        assertThat(RuleTests.check(rule, code.replace("Integer.class", "Long.class"))).isEmpty();
    }

    @Test
    public void handlesAnonymousNamedAndGenericImplementations() {
        String predicate = """
                public Predicate toPredicate(Root<Ledger> r, CriteriaQuery<?> q, CriteriaBuilder b) {
                    r.fetch("detail");
                    return b.conjunction();
                }
                """;
        String named = "class Loaded implements Specification<Ledger> {" + predicate + "}";
        String anonymous = "return repo.count(new Specification<Ledger>(){" + predicate + "});";
        FetchWithoutOwnerRule rule = new FetchWithoutOwnerRule();
        assertThat(RuleTests.check(rule, service("", anonymous))).hasSize(1);
        assertThat(RuleTests.check(rule, service("", "return repo.count(new Loaded());") + named)).hasSize(1);
        String generic = named.replace("class Loaded", "class Loaded<T>").replace("<Ledger>", "<T>");
        assertThat(RuleTests.check(rule, service("", "return repo.count(new Loaded<Ledger>());") + generic)).hasSize(1);
        String page = service("", "return repo.findAll(new Loaded(),PageRequest.of(0,8));") + named;
        assertThat(RuleTests.check(new FetchJoinWithPaginationRule(), page)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"e.id", "e.id,e.status", "count(distinct e)", "max(e.id)", "s", "s.cost",
            "new demo.Summary(e.id,e.status)", "new map(e.id as id, s.cost as cost)"})
    public void detectsScalarProjectionsWithFetchIncludingDynamicallyBuiltJpql(String select) {
        String source = service("", """
                StringBuilder stmt=new StringBuilder("select %s from Entry e");
                stmt.append(" left join fetch e.status s");
                return em.createQuery(stmt.toString()).getResultList();
                """.formatted(select));
        assertThat(RuleTests.check(new FetchWithoutOwnerRule(), source)).hasSize(1);
        assertThat(RuleTests.check(new FetchWithoutOwnerRule(), source.replace("join fetch", "join"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"e", "distinct e", "e.id, e", "e as entry", "e, s.cost",
            "new demo.Summary(e.id,e)", "new list(e,s.cost)"})
    public void selectedOwnerPermitsNestedFetch(String projection) {
        String jpql = "select " + projection + " from Entry e left join fetch e.status s left join fetch s.history";
        String action = "return em.createQuery(\"" + jpql + "\").getResultList();";
        assertThat(RuleTests.check(new FetchWithoutOwnerRule(), service("", action))).isEmpty();
    }

    @Test
    public void validatesCountAtRepositoryCreationEvenWithoutACaller() {
        String auto = "@Query(\"" + QUERY + "\")" + METHOD;
        FetchWithoutOwnerRule rule = new FetchWithoutOwnerRule();
        assertThat(scan(rule, auto, OLD)).singleElement().satisfies(finding -> assertThat(finding.message()).contains("countQuery"));
        assertThat(scan(rule, auto, CURRENT)).isEmpty();
        assertThat(scan(rule, auto, "")).isEmpty();
        assertThat(scan(rule, auto.replace("Page<", "Slice<"), OLD)).isEmpty();
        String explicit = "@Query(value=\"" + QUERY + "\",countQuery=\"select count(e) from Entry e\")" + METHOD;
        assertThat(scan(rule, explicit, OLD)).isEmpty();
        String bad = explicit.replace("count(e) from Entry e", "count(e) from Entry e left join fetch e.status");
        assertThat(scan(rule, bad, OLD)).hasSize(1);
        assertThat(scan(rule, bad, CURRENT)).hasSize(1);
    }
}
