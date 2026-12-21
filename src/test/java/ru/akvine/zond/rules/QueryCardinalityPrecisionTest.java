package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.SingleResultWithoutHandlingRule;
import ru.akvine.zond.rules.logical.JdbcTransactionWithoutRollbackRule;
import ru.akvine.zond.rules.logical.QueryParameterMismatchRule;
import ru.akvine.zond.rules.performance.SelectStarRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class QueryCardinalityPrecisionTest {
    private final SingleResultWithoutHandlingRule rule = new SingleResultWithoutHandlingRule();

    @Test
    public void emptyInputDoesNotRemoveAnAggregateRowUnlessTheQueryCanFilterTheGroup() {
        assertThat(RuleTests.lines(rule, """
                class Totals {
                    void run() {
                        jdbc.queryForObject("SELECT string_agg(DISTINCT title, ', ') FROM t WHERE id=?", String.class, id);
                        jdbc.queryForObject("SELECT count(*) FROM t group /* note */ by dept", Long.class);
                        jdbc.queryForObject("SELECT count(*) FROM t HAVING count(*) > 0", Long.class);
                        jdbc.queryForObject("SELECT count(*) OVER () FROM t", Long.class);
                        jdbc.queryForObject("SELECT count(*) FROM t limit 0", Long.class);
                        jdbc.queryForObject("SELECT x FROM t WHERE id in (SELECT max(id) FROM t)", Long.class);
                        jdbc.queryForObject("SELECT (SELECT sum(x) FROM extra) FROM t", Long.class);
                        jdbc.queryForObject("SELECT CASE WHEN COUNT(x)>0 THEN 1 ELSE 0 END FROM t", Long.class);
                        jdbc.queryForObject("SELECT name FROM t WHERE note='count(*)'", String.class);
                        jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM t)", Boolean.class);
                        jdbc.queryForObject("SELECT current_date FROM t WHERE active", Date.class);
                        jdbc.queryForObject("SELECT COUNT(*) FROM t WHERE name='group by'", Long.class);
                    }
                }
                """)).containsExactly(4, 5, 6, 7, 8, 9, 11, 13);
    }

    @Test
    public void structuralAnalysisOfDynamicSqlDoesNotDependOnTheVariableName() {
        String sql = """
                class Statements {
                    private static final String PREFIX = "select count(*) from ";
                    static String total(String table) { return PREFIX + qualified(table); }
                    static String qualified(String table) {
                        if (isQuoted()) { return "[" + table + "]"; }
                        return table;
                    }
                }
                """;
        String client = """
                class Client {
                    void run(String name, boolean cond) {
                        String query = Statements.total(name);
                        jdbc.queryForObject(query, Long.class);
                        String totalCount = "select id from users";
                        jdbc.queryForObject(totalCount, Long.class);
                        String plan = cond ? "select count(*) from users" : "select id from users";
                        jdbc.queryForObject(plan, Long.class);
                    }
                }
                """;
        assertThat(checkSources(sql, client))
                .extracting(Violation::line).containsExactly(6, 8);
        String grouped = sql.replace("return table;", "return table + \" group by id\";");
        assertThat(checkSources(grouped, client))
                .extracting(Violation::line).containsExactly(4, 6, 8);
    }

    private List<Violation> checkSources(String sql, String client) {
        return RuleTests.checkProject(rule, Map.of("Statements.java", sql, "Client.java", client));
    }

    @Test
    public void constructorReceivesDialectSqlFromAllKnownImplementations() {
        String generator = """
                class Generator {
                    private final String command;
                    Generator(String command) { this.command = command; }
                    Long next() { return jdbc.queryForObject(command, Long.class); }
                }
                """;
        String factories = """
                interface Dialect { String sql(String sequence); }
                class First implements Dialect {
                    public String sql(String sequence) { return "select nextval('" + sequence + "')"; }
                }
                class Second implements Dialect {
                    public String sql(String sequence) { return "SELECT nextval('" + sequence + "')"; }
                }
                class Factory {
                    Generator create(Dialect dialect, String name) { return new Generator(dialect.sql(name)); }
                }
                """;
        assertThat(RuleTests.checkProject(rule, Map.of("Generator.java", generator, "Factory.java", factories))).isEmpty();
        String other = factories.replace("SELECT nextval", "SELECT id FROM rows WHERE id=nextval");
        assertThat(RuleTests.checkProject(rule, Map.of("Generator.java", generator, "Factory.java", other))).hasSize(1);
    }

    @Test
    public void buildersDistinguishGroupingAndConflictSkippingFromPlainReturning() {
        assertThat(RuleTests.lines(rule, """
                class Dao {
                    void run() {
                        String count = SqlBuilder.select("count(*)").from(table).build();
                        jdbc.queryForObject(count, Long.class);
                        String group = SqlBuilder.select("count(*)").from(table).groupBy("id").build();
                        jdbc.queryForObject(group, Long.class);
                        String update = SqlBuilder.insertInto(table).set("k", ":v").onConflict("id").doUpdate("k").returning(id).build();
                        jdbc.queryForObject(update, Long.class);
                        String skip = SqlBuilder.insertInto(table).set("k", ":v").onConflict("id").doNothing().returning(id).build();
                        jdbc.queryForObject(skip, Long.class);
                        InsertBuilder insert = SqlBuilder.insertInto(table);
                        for (String column : names) { insert.set(column, "value"); }
                        jdbc.queryForObject(insert.returning(id).build(), Long.class);
                        jdbc.queryForObject("SELECT current_timestamp FROM custom_clock", Date.class);
                    }
                }
                """)).containsExactly(6, 10, 14);
    }

    @Test
    public void aggregateCriteriaAndItsGroupedOrArithmeticVariants() {
        String code = """
                class Totals {
                    Object total(EntityManager em, CriteriaBuilder cb, CriteriaQuery<Row> query) {
                        CompoundSelection<Row> result = cb.construct(Row.class, cb.sum(x), cb.avg(y));
                        CriteriaQuery<Row> selected = query.select(result);
                        selected.where(active);
                        return em.createQuery(selected).getSingleResult();
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("selected.where(active)", "query.groupBy(id)"))).containsExactly(6);
        assertThat(RuleTests.lines(rule, code.replace("selected.where(active)", "selected.having(active)"))).containsExactly(6);
        assertThat(RuleTests.lines(rule, code.replace("cb.sum(x), cb.avg(y)", "cb.sum(x, y)"))).containsExactly(6);
    }

    @Test
    public void correctExceptionHierarchyAndScopeAreRequired() {
        assertThat(RuleTests.lines(rule, """
                class Repository {
                    Object load() throws NoResultException { return query.getSingleResult(); }
                    void wrongCatch() {
                        try { query.getSingleResult(); } catch (NonUniqueResultException wrong) {}
                        try { query.getSingleResult(); } catch (IllegalStateException | NoResultException handled) {}
                        try { jdbc.queryForObject(sql, Long.class); } catch (PersistenceException wrongApi) {}
                        try { jdbc.queryForObject(sql, Long.class); } catch (DataAccessException enough) {}
                        try { submit(() -> query.getSingleResult()); } catch (RuntimeException wrongScope) {}
                    }
                    Object wrongContract() throws Exception { return query.getSingleResult(); }
                }
                """)).containsExactly(4, 6, 8, 10);
    }

    @Test
    public void repeatedAnnotationMismatchHasOneExplanationAndMissingFilterStaysSeparate() {
        List<Violation> findings = RuleTests.check(new QueryParameterMismatchRule(), """
                interface Queries {
                    @Query("from Row where p=:kind or note=:kind")
                    List<Row> load(@Param("type") String kind, @Param("owner") Long owner);
                }
                """);
        assertThat(findings).hasSize(2);
        assertThat(findings.getFirst().message()).contains(":kind", "@Param(\"type\")");
        assertThat(findings.getLast().message()).contains("@Param(\"owner\")");
    }

    @Test
    public void selectStarChecksTheProjectionOfTheOuterSelect() {
        assertThat(RuleTests.lines(new SelectStarRule(), """
                class Queries {
                    void load() {
                        jdbc.query("with x as (select id from t) select x.* from x", mapper);
                        jdbc.query("select /* hint */ u.id, p.* from users u join posts p on u.id=p.owner", mapper);
                        jdbc.query("select t.a * t.b from t", mapper);
                        jdbc.query("select count(*) from t", mapper);
                        jdbc.query("select 1 where exists(select * from t)", mapper);
                    }
                }
                """)).containsExactly(3, 4);
    }

    @Test
    public void rollbackMustFinishTheRightTransaction() {
        assertThat(RuleTests.lines(new JdbcTransactionWithoutRollbackRule(), """
                class Writes {
                    void wrong(Connection first, Connection other) {
                        first.setAutoCommit(false);
                        other.rollback();
                    }
                    void deferred(Connection first) {
                        first.setAutoCommit(false);
                        queue.submit(() -> first.rollback());
                    }
                    void correct(Connection first) {
                        first.setAutoCommit(false);
                        Connection alias = first;
                        try { update(first); } catch (SQLException failure) { alias.rollback(); }
                    }
                    void old(Connection first) {
                        first.rollback();
                        first.setAutoCommit(false);
                    }
                }
                """)).containsExactly(3, 7, 17);
    }
}
