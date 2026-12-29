package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.expression.EvaluationException;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.QueryParameterMismatchRule;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class QueryExpressionPrecisionTest {
    private static final QueryParameterMismatchRule RULE = new QueryParameterMismatchRule();
    private static final SpelExpressionParser PARSER = new SpelExpressionParser();
    private static final List<Filter> FILTERS = List.of(new Filter(7), new Filter(7));

    public record Filter(int id) {
    }

    public record Pair(String valid, String wrong) {
    }

    public static Stream<Pair> expressions() {
        return Stream.of(
                new Pair("[1][0].id", "[2][0].id"),
                new Pair("#root[1][1].id", "#root[2][1].id"),
                new Pair("#this[1][1].id", "#this[2][1].id"),
                new Pair("T(java.lang.Math).max([1][0].id, 1)", "T(java.lang.Math).max([2][0].id, 1)"),
                new Pair("#filters[0].id", "#criteria[0].id"),
                new Pair("#filters[1].id", "#filter[1].id"),
                new Pair("#filters[0].id", "#filtres[0].id"),
                new Pair("#filters.![#this.id][0]", "#filers.![#this.id][0]"),
                new Pair("#filters[1].id + [1][0].id - 7", "#filters[1].id + [2][0].id - 7"),
                new Pair("#filters[1].id + #filters[0].id - 7", "#filters[1].id + #criteria[0].id - 7")
        );
    }

    @ParameterizedTest
    @MethodSource("expressions")
    public void verifiesRootArrayAndNamedReferencesWithSpring(Pair pair) {
        StandardEvaluationContext evaluation = new StandardEvaluationContext(new Object[]{"paging", FILTERS});
        evaluation.setVariable("filters", FILTERS);
        assertThat(PARSER.parseExpression(pair.valid()).getValue(evaluation)).isEqualTo(7);
        assertThatThrownBy(() -> PARSER.parseExpression(pair.wrong()).getValue(evaluation))
                .isInstanceOfAny(EvaluationException.class, IndexOutOfBoundsException.class);

        assertThat(check(pair.valid())).isEmpty();
        assertThat(check(pair.wrong())).singleElement()
                .extracting(Violation::message).asString().contains("SpEL");
    }

    public static List<Violation> check(String expression) {
        return RuleTests.check(RULE, """
                interface Orders extends JpaRepository<Order, Long> {
                    @Query("from Order o where o.id=:#{EXPRESSION}")
                    List<Order> find(Pageable page, @Param("filters") List<Filter> criteria);
                }
                """.replace("EXPRESSION", expression));
    }

    @Test
    public void positionOfCollectionElementCannotConsumeAnotherParameter() {
        List<Violation> problems = RuleTests.check(RULE, """
                interface Orders extends JpaRepository<Order, Long> {
                    @Query("from Order o where o.id=:#{#filters[1].id}")
                    List<Order> wrong(@Param("filters") List<Filter> filter, @Param("other") int id);
                    @Query("from Order o where o.id=:#{#filters[1].id + [1]}")
                    List<Order> valid(@Param("filters") List<Filter> filter, @Param("other") int id);
                    @Query("from Order o where o.id=?1")
                    List<Order> numbered(Pageable page, @Param("id") long value);
                }
                """);
        assertThat(problems).singleElement().extracting(Violation::message).asString().contains("other");
    }

    @Test
    public void verifiesCountQueryAndSkipsUnusedParametersWhenOnlyOneIndexIsWrong() {
        List<Violation> problems = RuleTests.check(RULE, """
                interface Orders extends JpaRepository<Order, Long> {
                    @Query(value = "from Order o where o.id=:#{[0]}",
                            countQuery = "select count(o) from Order o where o.id=:#{[-1]}")
                    List<Order> find(@Param("id") long value);
                    @Query("from Order o where o.id=:#{[2]}")
                    List<Order> wrong(@Param("id") long value);
                }
                """);
        assertThat(problems).extracting(Violation::line).containsExactly(2, 5);
        assertThat(problems.getFirst().message()).contains("countQuery", "[-1]");
        assertThat(problems.getLast().message()).contains("SpEL", "[2]");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "#filters[1].id + #pageable.pageSize",
            "#filters[1].id + #tenantCode",
            "#filters[1].id + #entityName.length()",
            "#root.length > 2 ? [2] : [1][0].id",
            "#filters[0].id ?: [8]",
            "#filters[0].id + '[8] #filtres'.length()",
            "#filters.![#this[3]][0]",
            "@custom.lookup(#root)",
            "#root[#index]",
            "#filters.",
            "#filters[0].id + {'key': #filters[1].id}['key']"
    })
    public void respectsGuardedAccessNestedScopesAndUnknownExtensions(String expression) {
        assertThat(check(expression)).isEmpty();
    }

    @Test
    public void quotedTextAndSqlCommentsAreNotExpressions() {
        assertThat(RuleTests.lines(RULE, """
                interface Orders extends JpaRepository<Order, Long> {
                    @Query("from Order o where o.note=':#{[9]}' and o.id=:id /* :#{#filtres} */")
                    List<Order> find(@Param("id") long id);
                }
                """)).isEmpty();
    }
}
