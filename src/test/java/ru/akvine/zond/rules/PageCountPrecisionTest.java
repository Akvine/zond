package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.PageWithoutTotalRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class PageCountPrecisionTest {
    private static final String IMPORTS = """
            import org.springframework.data.domain.*;
            import org.springframework.data.jpa.repository.JpaRepository;
            import java.util.*;
            import java.util.stream.*;
            import java.util.function.*;
            """;
    private static final String REPOSITORY = IMPORTS + """
            public interface Orders extends JpaRepository<Order,Long> {
                Page<Order> findByStatus(String status, Pageable request);
                Slice<Order> findByStatus(int status, Pageable request);
                default Page<Order> cached(Pageable input) {return Page.empty();}
            }
            """;
    private static final String SERVICE = IMPORTS + """
            class Api {
                Orders orders;
                public void run() {
                    Pageable p = PageRequest.ofSize(20);
                    %s
                }
                public List<Order> show(Page<Order> value){return value.getContent();}
                public long total(Page<Order> value){return value.getTotalElements();}
                public Page<Order> load(Pageable input){return orders.findAll(input);}
                public void forEach(Iterable<Order> values){values.forEach(System.out::println);}
            }
            """;

    public static List<Violation> scan(String code) {
        return RuleTests.checkProject(new PageWithoutTotalRule(), Map.of(
                "Api.java", SERVICE.formatted(code), "Orders.java", REPOSITORY));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "orders.findAll(p).getContent();",
            "orders.findByStatus(\"new\",p).stream().findFirst();",
            "orders.findAll(Pageable.ofSize(3)).map(x->x).toList();",
            "orders.findAll(PageRequest.of(0,10000)).isEmpty();",
            "Page<Order> x=orders.findAll(p);Page<Order> copy=x;copy.forEach(System.out::println);",
            "Page<Order> x;x=orders.findAll(p);x.getNumberOfElements();",
            "Page<Order> x=orders.findAll(p);x=Page.empty();x.getTotalPages();",
            "Page<Order> x=orders.findAll(p);Supplier<Long> unused=x::getTotalElements;x.getContent();",
            "Page<Order> x=orders.findAll(p);Supplier<Long> unused=()->x.getTotalElements();x.getContent();",
            "Page<Order> x=orders.findAll(p);Stream.of(1).map(i->x.getTotalElements());x.getContent();",
            "Page<Order> x=orders.findAll(p);if(false){x.getTotalElements();}x.getContent();",
            "for(Order row:orders.findAll(p)){Objects.requireNonNull(row);}",
            "forEach(orders.findAll(p));",
            "show(orders.findAll(p));",
            "load(p).map(x->x).toList();",
            "Optional.of(orders.findAll(p)).ifPresent(x->x.toList());",
            "Optional.of(orders.findAll(p)).map(Page::getContent);",
            "Runnable run=()->{orders.findAll(p).getContent();};run.run();"
    })
    public void identifiesQueriesThatCanAvoidAnExtraCount(String code) {
        assertThat(scan(code)).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("может", "COUNT");
            assertThat(finding.confidence()).isEqualTo(Confidence.SUSPICION);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "orders.findAll(p).hasNext();",
            "orders.findAll(p).isLast();",
            "orders.findAll(p).nextPageable();",
            "orders.findAll(p).map(x->x).nextOrLastPageable();"
    })
    public void suggestsSliceWhenNextPageIsNeeded(String code) {
        assertThat(scan(code)).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("Slice").doesNotContain("List"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "orders.findByStatus(1,p).getContent();",
            "orders.cached(p).getContent();",
            "orders.findAll(Pageable.unpaged()).getContent();",
            "Pageable all=Pageable.unpaged(Sort.by(\"id\"));orders.findAll(all).getContent();",
            "load(Pageable.unpaged()).getContent();",
            "orders.findAll(p).map(x->x).getTotalElements();",
            "orders.findAll(p).toString();",
            "Page<Order> x=orders.findAll(p);x.getContent();x.getTotalPages();",
            "Page<Order> x=orders.findAll(p);Page<Order> y=x;x=Page.empty();y.getTotalElements();",
            "Page<Order> x=orders.findAll(p);Supplier<Long> read=x::getTotalElements;read.get();",
            "Page<Order> x=orders.findAll(p);Supplier<Long> read=()->x.getTotalElements();read.get();",
            "Page<Order> x=orders.findAll(p);Stream.of(1).map(i->x.getTotalElements()).toList();",
            "total(orders.findAll(p));",
            "load(p).getTotalElements();",
            "Optional.of(orders.findAll(p)).ifPresent(x->x.getTotalPages());",
            "Optional.of(orders.findAll(p)).map(Page::getTotalPages);",
            "Runnable unused=()->{orders.findAll(p).getContent();};",
            "remoteClient.write(orders.findAll(p));"
    })
    public void respectsRealTotalUseOrAbsenceOfCount(String code) {
        assertThat(scan(code)).isEmpty();
    }

    @Test
    public void keepsUnpagedAndPagedCallsSeparate() {
        String body = "load(Pageable.unpaged()).getContent();load(p).getTotalPages();";
        assertThat(scan(body)).isEmpty();
        PageWithoutTotalRule rule = new PageWithoutTotalRule();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths","true")));
        assertThat(RuleTests.checkProject(rule, Map.of(
                "Api.java",SERVICE.formatted(body + "load(p).getContent();"), "Orders.java",REPOSITORY)))
                .singleElement().satisfies(finding -> assertThat(finding.steps()).hasSize(2));
    }

    @Test
    public void rejectsCustomTypesAndEscapingPages() {
        assertThat(RuleTests.check(new PageWithoutTotalRule(), """
                import custom.Page;
                interface OrderRepository extends JpaRepository<Order,Long> {
                    Page<Order> report(Pageable pageable);
                }
                class Controller {
                    OrderRepository orders;
                    public void query(Pageable pageable) {orders.report(pageable).getContent();}
                }
                """)).isEmpty();
        String controller = IMPORTS + """
                class Controller {
                    Orders orders;
                    public Page<Order> list(Pageable request) {return orders.findAll(request);}
                }
                """;
        assertThat(RuleTests.checkProject(new PageWithoutTotalRule(),
                Map.of("Api.java",controller,"Orders.java",REPOSITORY))).isEmpty();
    }
}
