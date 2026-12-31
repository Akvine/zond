package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.PaginationWithoutSortRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class PageOrderPrecisionTest {
    private static final String IMPORTS = """
            import org.springframework.data.domain.*;
            import org.springframework.data.jpa.repository.*;
            import static org.springframework.data.domain.PageRequest.of;
            import java.util.*;
            """;
    private static final String REPOSITORY = IMPORTS + """
            public interface Orders extends JpaRepository<Order, Long> {
                Page<Order> findByStatusOrderByIdAsc(String status, Pageable request);
                @Query("select o from Order o order by o.id")
                Page<Order> search(String status, Pageable request);
                @Query("select o from Order o where exists (select x from Order x order by x.id)")
                Page<Order> search(int status, Pageable request);
                @Query("select o from Order o")
                Page<Order> findByIdOrderByIdAsc(int id, Pageable request);
            }
            """;
    private static final String SERVICE = IMPORTS + """
            class Api {
                Orders orders;
                public void run() {
                    Sort none=Sort.unsorted();
                    Sort ordered=Sort.by("id");
                    %s
                }
                public void load(Pageable input) {orders.findAll(input);}
                public void reset(PageRequest input) {orders.findAll(input.withSort(Sort.by("id")));}
                %s
                public Sort order() {return Sort.unsorted();}
            }
            """;

    public static List<Violation> scan(String code) {
        String factory = code.contains("request(")
                ? "public Pageable request(int page) {return PageRequest.of(page,5);}" : "";
        return RuleTests.checkProject(new PaginationWithoutSortRule(),
                Map.of("Api.java", SERVICE.formatted(code, factory), "Orders.java", REPOSITORY));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "orders.findAll(of(2, 4));",
            "orders.findAll(org.springframework.data.domain.PageRequest.of(1,8));",
            "orders.findAll(Pageable.ofSize(4).withPage(3));",
            "orders.findAll(PageRequest.ofSize(4).next());",
            "orders.findAll(PageRequest.of(3,8).previousOrFirst());",
            "orders.findAll(PageRequest.of(2,8,ordered).withSort(none));",
            "orders.findAll(PageRequest.of(2,8,none.and(none)));",
            "orders.findAll(PageRequest.of(2,8,none.descending()));",
            "orders.findAll(PageRequest.of(2,8,Sort.by(List.of())));",
            "orders.findAll(PageRequest.of(2,8,order()));",
            "PageRequest p=PageRequest.of(2,8);p.withSort(ordered);orders.findAll(p);",
            "Pageable p=PageRequest.of(1,8,ordered);p=PageRequest.of(2,8);load(p);",
            "orders.findAll(request(2));",
            "load(PageRequest.ofSize(4).withPage(3));",
            "orders.search(1,PageRequest.of(2,8));",
            "orders.findByIdOrderByIdAsc(1,PageRequest.of(2,8));"
    })
    public void checksOrderOfTheActualQuery(String code) {
        assertThat(scan(code)).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("ORDER BY");
            assertThat(finding.confidenceOrDefault()).isEqualTo(Confidence.PROBABLE);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "orders.findAll(PageRequest.of(1,8,Sort.Direction.DESC,\"id\"));",
            "orders.findAll(PageRequest.of(1,8,none.and(ordered)));",
            "orders.findAll(PageRequest.of(2,8).withPage(0));",
            "orders.findAll(PageRequest.of(1,8).previousOrFirst());",
            "orders.findAll(PageRequest.of(5,8).first());",
            "int k=4;k=0;orders.findAll(PageRequest.of(k,8));",
            "orders.findAll(request(0));",
            "PageRequest p=PageRequest.of(1,8);PageRequest q=p.withSort(ordered);orders.findAll(q);",
            "PageRequest p=PageRequest.of(1,8);p=p.withSort(ordered);orders.findAll(p);",
            "Pageable p=PageRequest.of(1,8);orders.findAll(PageRequest.ofSize(p.getPageSize()));",
            "Pageable p=PageRequest.of(2,8);p=Pageable.unpaged();orders.findAll(p);",
            "reset(PageRequest.of(1,8));",
            "Runnable unused=()->orders.findAll(PageRequest.of(2,8));",
            "orders.search(\"x\",PageRequest.of(2,8));",
            "orders.findByStatusOrderByIdAsc(\"x\",PageRequest.of(2,8));",
            "orders.findAll(Pageable.unpaged());"
    })
    public void acceptsFixedFirstPageAndEffectiveOrder(String code) {
        assertThat(scan(code)).isEmpty();
    }

    public static List<Violation> sql(String body) {
        return RuleTests.check(new PaginationWithoutSortRule(), """
                class DataAccess {
                    JdbcTemplate jdbc;
                    EntityManager em;
                    public void find(int skip) {
                        %s
                    }
                }
                """.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc.queryForList(\"select id from orders /*order by id*/ limit 8 offset ?\",skip);",
            "jdbc.queryForList(\"select id from orders where title='order by id' limit 8 offset ?\",skip);",
            "jdbc.queryForList(\"select row_number() over(order by id) from orders offset ? rows\",skip);",
            "jdbc.queryForList(\"with x as (select id from orders order by id) select id from orders offset ? rows\",skip);",
            "jdbc.queryForList(\"select id from orders limit 8 offset (? + 5)\",skip);",
            "jdbc.queryForList(\"select id from orders limit 3, 5\");",
            "jdbc.queryForList(\"select id from orders limit 8 offset \"+skip);",
            "StringBuilder q=new StringBuilder(\"select id from orders\");q.append(\" limit 8 offset ?\");jdbc.queryForList(q.toString(),skip);",
            "em.createQuery(\"select x from Order x\").setFirstResult(skip).setMaxResults(4).getResultList();",
            "Query a=em.createNativeQuery(\"select id from orders\");Query b=a;b.setFirstResult(8);a.getResultList();"
    })
    public void identifiesRealOffsetOnAnUnorderedResult(String body) {
        assertThat(sql(body)).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("ORDER BY").doesNotContain("select id", "orders", "title"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc.queryForList(\"select id from orders order /* sort */ by id limit 5 offset ?\",skip);",
            "jdbc.queryForList(\"select id from orders limit 5 offset 0\");",
            "jdbc.queryForList(\"select id from orders limit 5 offset ?\",0);",
            "jdbc.queryForList(\"select id from orders limit 0, 5\");",
            "jdbc.queryForList(\"select id from orders where title='offset 7'\");",
            "jdbc.queryForList(\"select id from orders where exists (select id from orders limit 5 offset ?)\",skip);",
            "String sample=\"select id from orders limit ? offset ?\";",
            "String q=\"select id from orders limit 5 offset 4\";q=\"select id from orders order by id limit 5 offset 4\";jdbc.queryForList(q);",
            "em.createQuery(\"select x from Order x order by x.id\").setFirstResult(9).getResultList();",
            "Query q=em.createQuery(\"select x from Order x\");q.setFirstResult(9);q.setFirstResult(0);q.getResultList();",
            "Query q=em.createQuery(\"select x from Order x\");q.setFirstResult(9);",
            "em.createQuery(\"select x from Order x\").setFirstResult(0).getResultList();"
    })
    public void ignoresDeadTextAndResetOffset(String body) {
        assertThat(sql(body)).isEmpty();
    }

    @Test
    public void tracesCrossFileTransferOnlyWhenEnabled() {
        String loader = IMPORTS + """
                class Loader {
                    Orders orders;
                    public void read(Pageable input) {orders.findAll(input);}
                }
                """;
        String caller = IMPORTS + """
                class Api {
                    Loader service;
                    public void list(int page) {service.read(PageRequest.of(page,10));}
                }
                """;
        Map<String,String> files = Map.of("Loader.java",loader,"Api.java",caller,"Orders.java",REPOSITORY);
        PaginationWithoutSortRule rule = new PaginationWithoutSortRule();
        assertThat(RuleTests.checkProject(rule,files)).singleElement().satisfies(finding ->
                assertThat(finding.steps()).isNullOrEmpty());
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths","true")));
        assertThat(RuleTests.checkProject(rule,files)).singleElement().satisfies(finding -> {
            assertThat(finding.file().getFileName().toString()).isEqualTo("Api.java");
            assertThat(finding.steps()).hasSize(3);
        });
    }

    @Test
    public void checksControllerDefaultsAndQueryTogether() {
        String controller = IMPORTS + """
                @RestController class Api {
                    Orders orders;
                    @GetMapping public Page<Order> list(%s Pageable p) {return orders.%s;}
                }
                """;
        Map<String,String> files = Map.of("Api.java",controller.formatted("", "search(\"active\",p)"), "Orders.java",REPOSITORY);
        assertThat(RuleTests.checkProject(new PaginationWithoutSortRule(),files)).isEmpty();
        for (String annotation : List.of("@SortDefault(\"id\")","@SortDefault(sort={\"id\"})","@PageableDefault(sort=\"id\")")) {
            assertThat(RuleTests.check(new PaginationWithoutSortRule(),
                    controller.formatted(annotation,"findAll(p)"))).isEmpty();
        }
        for (String annotation : List.of("", "@SortDefault", "@PageableDefault(sort={})", "@PageableDefault(size=8)")) {
            assertThat(RuleTests.check(new PaginationWithoutSortRule(),
                    controller.formatted(annotation,"findAll(p)"))).hasSize(1);
        }
    }

    public static List<Violation> specification(String predicate, String composed) {
        String code = """
                Specification<Order> first=(r,q,b)->{ %s return b.conjunction(); };
                Specification<Order> second=(r,q,b)->b.conjunction();
                orders.findAll(%s, PageRequest.of(2,8));
                """.formatted(predicate, composed);
        return RuleTests.checkProject(new PaginationWithoutSortRule(), Map.of(
                "Api.java", SERVICE.formatted(code, ""),
                "Orders.java", REPOSITORY.replace("JpaRepository<Order, Long>", "JpaRepository<Order, Long>, JpaSpecificationExecutor<Order>")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "q.orderBy(b.asc(r.get(\"id\")));",
            "if(q.getResultType()!=Long.class){q.orderBy(b.asc(r.get(\"id\")));}",
            "if(!Long.class.equals(q.getResultType())){q.orderBy(b.desc(r.get(\"id\")));}",
            "if(Long.class.equals(q.getResultType())){return b.conjunction();}q.orderBy(b.asc(r.get(\"id\")));",
            "CriteriaQuery<?> t=q;t.orderBy(b.desc(r.get(\"id\")));"
    })
    public void recognizesOrderingOnTheEntitySelection(String predicate) {
        assertThat(specification(predicate,"first")).isEmpty();
        assertThat(specification(predicate,"first.and(second)")).isEmpty();
        assertThat(specification(predicate,"Specification.anyOf(second,first)")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "b.asc(r.get(\"id\"));",
            "q.orderBy(b.asc(r.get(\"id\")));q.orderBy();",
            "q.orderBy(b.asc(r.get(\"id\")));q.orderBy(List.of());",
            "if(Long.class.equals(q.getResultType())){q.orderBy(b.desc(r.get(\"id\")));}",
            "if(false){q.orderBy(b.desc(r.get(\"id\")));}"
    })
    public void detectsMissingOrRemovedOrdering(String predicate) {
        assertThat(specification(predicate,"first")).hasSize(1);
        assertThat(specification(predicate,"second.or(first)")).hasSize(1);
    }

    @Test
    public void honorsTheLastSpecificationThatChangesOrder() {
        String clear = "first.and((root,query,builder)->{query.orderBy();return builder.conjunction();})";
        assertThat(specification("q.orderBy(b.asc(r.get(\"id\")));",clear)).hasSize(1);
        assertThat(specification("q.orderBy(b.asc(r.get(\"id\")));","second")).hasSize(1);
    }
}
