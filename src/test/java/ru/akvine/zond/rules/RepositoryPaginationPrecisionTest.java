package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.QueryParameterMismatchRule;
import ru.akvine.zond.rules.logical.RepositoryPaginationRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RepositoryPaginationPrecisionTest {
    private static final String REPOSITORY = """
            import org.springframework.data.domain.*;
            import org.springframework.data.repository.Repository;
            import java.util.*;
            interface Orders extends Repository<Row,Long> {
                METHOD;
            }
            """;
    private static final RepositoryPaginationRule RULE = new RepositoryPaginationRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "Page<Row> findByStatus(String status)",
            "Page<Row> findByStatus(String status, Limit cap)",
            "java.util.concurrent.CompletableFuture<Page<Row>> findByStatus(String status)",
            "List<Row> findById(long key, Pageable page, Sort sort)",
            "List<Row> findById(long key, Limit cap, PageRequest request)",
            "List<Row> findAll(Pageable first, Pageable second)",
            "List<Row> findAll(Sort first, Sort second)",
            "List<Row> findAll(Limit first, Limit second)",
            "Window<Row> findAll(ScrollPosition first, ScrollPosition second)",
            "Window<Row> findByTag(String tag, Limit cap)",
            "Optional<Row> getByName(String name, Pageable page)",
            "Row findByCode(String code, Pageable page)",
            "Row[] readByName(String name, Pageable page)",
            "Set<Row> searchByName(String name, Pageable page)",
            "List<Row> findAll(ScrollPosition pos, Limit cap)",
            "Slice<Row> findAll(ScrollPosition pos)",
            "java.util.stream.Stream<Row> streamAllBy(ScrollPosition pos)",
            "@Query(\"from Row r\") Page<Row> custom()"
    })
    public void incompatibleSignaturesReportOneProblemOnTheMethod(String method) {
        List<Violation> findings = RuleTests.check(RULE, REPOSITORY.replace("METHOD", method));
        assertThat(findings).singleElement().extracting(Violation::line).isEqualTo(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Page<Row> findByName(String name, Pageable page)",
            "Page<Row> findAll(PageRequest page)",
            "java.util.concurrent.CompletableFuture<List<Row>> findByName(String name, Pageable page)",
            "List<Row> findAll(Limit cap, Sort sort)",
            "Window<Row> findAll(ScrollPosition pos, Limit cap)",
            "Window<Row> findAll(OffsetScrollPosition pos)",
            "Window<Row> findAll(Pageable page)",
            "Window<Row> findAll(Pageable page, ScrollPosition pos)",
            "Slice<Row> findByCode(String code)",
            "List<Row> readByName(String name, KeysetScrollPosition pos)",
            "Set<Row> findById(long id, PageRequest req)",
            "Optional<List<Row>> findByCode(String code, Pageable page)",
            "java.util.stream.Stream<Row> streamAllBy(Pageable page)",
            "default Page<Row> findAll() { return findAll(Pageable.unpaged()); }",
            "static Page<Row> findFirst() { return empty(); }"
    })
    public void leavesValidCombinationsAndConcreteImplementationsAlone(String method) {
        assertThat(RuleTests.lines(RULE, REPOSITORY.replace("METHOD", method))).isEmpty();
    }

    @Test
    public void followsRealParentsAndExcludesLookalikes() {
        RuleTests.project(Map.of(
                "Base.java", "interface Base<T> extends JpaRepository<T,Long> {}",
                "Orders.java", "interface Orders extends Base<Row> { Page<Row> findAll(); }",
                "Facade.java", "interface Facade { Page<Row> findAll(); }",
                "View.java", "interface View extends Base<Row> { class Page<T> {} Page<Row> findAll(); }"
        )).forEach(file -> assertThat(RULE.check(file)).hasSize(file.path().endsWith("Orders.java") ? 1 : 0));
    }

    @Test
    public void localSortAndLimitAreOrdinaryParametersForBothRules() {
        String body = """
                import custom.Sort;
                class Limit {}
                interface Entries extends JpaRepository<Row, Long> {
                    @Query("from Row r where r.kind=:sort and r.ceiling=:cap")
                    List<Row> findByKind(@Param("sort") Sort sort, @Param("cap") Limit cap, Pageable page);
                }
                """;
        assertThat(RuleTests.lines(RULE, body)).isEmpty();
        assertThat(RuleTests.lines(new QueryParameterMismatchRule(), body)).isEmpty();
    }
}
