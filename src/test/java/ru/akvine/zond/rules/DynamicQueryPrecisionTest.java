package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DaoQueryParameterMismatchRule;
import ru.akvine.zond.rules.logical.DeleteWithoutWhereRule;
import ru.akvine.zond.rules.logical.QueryExecutionModeRule;
import ru.akvine.zond.rules.logical.SqlNullComparisonRule;
import ru.akvine.zond.rules.logical.SqlWriteShapeRule;
import ru.akvine.zond.rules.logical.UnknownFieldInQueryRule;
import ru.akvine.zond.rules.logical.UnknownSqlColumnRule;
import ru.akvine.zond.rules.logical.UpdateWithoutWhereRule;
import ru.akvine.zond.rules.support.SqlSources;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class DynamicQueryPrecisionTest {
    @TempDir
    public Path directory;

    public ScanContext database(String source) {
        return new ProjectFixture(directory).write("db/migration/V1__schema.sql", """
                create table orders(id bigint primary key, total integer);
                create table users(id bigint primary key, login varchar(32));
                """).source("Dao.java", source).context();
    }

    public List<String> queries(String body) {
        SourceFile source = RuleTests.parse(Path.of("Dao.java"),
                "class Dao { void run(JdbcTemplate jdbc, boolean filter, String extra) { " + body + " } }");
        return SqlSources.javaQueries(source).stream().map(SqlSources.Query::text).toList();
    }

    @Test
    public void checksAtExecutionAndDoesNotReportIntermediateDelete() {
        String source = """
                class Dao {
                    void run(JdbcTemplate jdbc, boolean filter, String extra) {
                        String sql = "delete from orders";
                        sql += " where id = ?";
                        jdbc.update(sql, 1);
                        String query = "delete from users";
                        jdbc.update(query + " where id = ?", 1);
                        String partialSql = "delete from users";
                        jdbc.update(partialSql + extra);
                        String delete = "delete from orders";
                        if (filter) { delete += " where total = 0"; }
                        jdbc.update(delete);
                    }
                }
                """;
        assertThat(RuleTests.lines(new DeleteWithoutWhereRule(), source)).containsExactly(12);
    }

    @Test
    public void tracksChangedVariablesBeforeEachReadAndClearedBuilder() {
        assertThat(queries("""
                StringBuilder sql = new StringBuilder(128);
                sql.append("select ").append("id").append(" from users");
                jdbc.queryForList(sql.toString());
                sql.setLength(0);
                sql.append("delete from orders");
                jdbc.update(sql.append(" where total=0").toString());
                """)).containsExactly("select id from users", "delete from orders where total=0");
    }

    @Test
    public void conditionsPreventImpossibleCombinationsAndRespectEarlyExits() {
        assertThat(queries("""
                StringBuffer sql = new StringBuffer("update orders set total=0");
                if (filter) { sql.append(" where id=1"); }
                if (!filter) { return; }
                jdbc.update(sql.toString());
                String text;
                if (filter) { text="select login"; } else { text="select total"; }
                text = text + (filter ? " from users" : " from orders");
                jdbc.queryForList(text);
                """)).containsExactly("update orders set total=0 where id=1", "select login from users");
    }

    @Test
    public void checksOptionalWhereOnAnUpdateOnlyWhenAnUnrestrictedPathReachesTheCall() {
        String source = """
                class Dao {
                    void run(JdbcTemplate jdbc, boolean filter) {
                        StringBuilder text = new StringBuilder("update orders set total=0");
                        if (filter) { text.append(" where id=1"); }
                        if (filter) { jdbc.update(text.toString()); }
                        jdbc.update(text.toString());
                    }
                }
                """;
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), source)).containsExactly(6);
    }

    @Test
    public void skipsEscapedBuildersUnsupportedLoopsAndRecursiveHelpers() {
        assertThat(queries("""
                StringBuilder first = new StringBuilder("delete from users");
                addFilters(first);
                jdbc.update(first.toString());
                StringBuilder second = new StringBuilder("delete from users");
                for (String piece : values) { second.append(piece); }
                jdbc.update(second.toString());
                String sql = "delete from users";
                if (filter) { sql += extra; }
                jdbc.update(sql);
                """)).isEmpty();
        assertThat(RuleTests.lines(new DeleteWithoutWhereRule(), """
                class Dao {
                    private String query() { return "delete from users" + query(); }
                    void run(JdbcTemplate jdbc) { jdbc.update(query()); }
                }
                """)).isEmpty();
    }

    @Test
    public void formatsByArgumentNumberAndModelsJoinsAndLiteralReplacement() {
        assertThat(queries("""
                jdbc.queryForList(String.format(Locale.ROOT, "select %2$s from %1$s where id=%3$d", "orders", "total", 7));
                jdbc.queryForList("select %s from users where login like '%%me%%'%n".formatted("login"));
                jdbc.queryForList(String.join(" ", List.of("select", "id", "from orders")));
                jdbc.queryForList(String.join(" ", new String[]{"select", "login", "from users"}));
                StringJoiner parts = new StringJoiner(" ");
                parts.add("select").add("total");
                parts.add("from orders");
                jdbc.queryForList(parts.toString());
                jdbc.queryForList(" select {c} ".replace("{c}", "id").concat("from users").strip());
                jdbc.queryForList("%999999999s".formatted("select id from orders"));
                """)).containsExactly("select total from orders where id=7", "select login from users where login like '%me%'\n",
                        "select id from orders", "select login from users", "select total from orders", "select id from users");
    }

    @Test
    public void onlyResolvesUnambiguousHelpersAndBindsTheirArgumentsPerInvocation() {
        ScanContext context = database("""
                class Dao {
                    private String select(String col, boolean users) {
                        if (users) { return "select " + col + " from users"; }
                        return "select " + col + " from orders";
                    }
                    String open() { return "select missing from users"; }
                    void run(JdbcTemplate jdbc) {
                        jdbc.queryForList(select("login", true));
                        jdbc.queryForList(select("total", false));
                        jdbc.queryForList(select("total", true));
                        jdbc.queryForList(open());
                    }
                }
                """);
        assertThat(new UnknownSqlColumnRule().checkContext(context)).extracting(Violation::line).containsExactly(10);
    }

    @Test
    public void supportsStaticHelpersFromAnotherClassAndSwitchArms() {
        List<SourceFile> project = RuleTests.project(Map.of(
                "Queries.java", "class Queries { static String by(String column) { return \"select \" + column + \" from users\"; } }",
                "Dao.java", """
                        class Dao {
                            void read(JdbcTemplate jdbc, int mode) {
                                String key = switch(mode) { case 1 -> "id"; default -> "login"; };
                                jdbc.queryForList(Queries.by(key));
                            }
                        }
                        """));
        assertThat(project.stream().flatMap(source -> SqlSources.javaQueries(source).stream())
                .map(SqlSources.Query::text)).containsExactlyInAnyOrder("select id from users", "select login from users");
    }

    @Test
    public void checksSchemaForCorrelatedQueriesAndReportsIdenticalDefectsOnce() {
        ScanContext context = database("""
                class Dao {
                    void read(JdbcTemplate jdbc, boolean useOrders) {
                        String table = useOrders ? "orders" : "users";
                        String col = !useOrders ? "login" : "total";
                        jdbc.queryForList("select " + col + " from " + table);
                        StringBuilder sql = new StringBuilder("select stale from orders");
                        if (useOrders) { sql.append(" where total = null"); }
                        jdbc.queryForList(sql.toString());
                        jdbc.update("insert into orders (id, total) values (%d)".formatted(1));
                    }
                }
                """);
        assertThat(new UnknownSqlColumnRule().checkContext(context)).extracting(Violation::line).containsExactly(8);
        assertThat(new SqlNullComparisonRule().checkContext(context)).extracting(Violation::line).containsExactly(8);
        assertThat(new SqlWriteShapeRule().checkContext(context)).extracting(Violation::line).containsExactly(9);
    }

    @Test
    public void checksJpqlPathsAndParametersInFormattedAndAppendedQueries() {
        String source = """
                @Entity class User { @Id long id; String login; }
                class Dao {
                    void run(EntityManager em, String filter) {
                        StringBuilder q = new StringBuilder("select u from User u");
                        if (filter != null) { q.append(" where u.logni=:name"); }
                        Query query = em.createQuery(q.toString());
                        if (filter != null) { query.setParameter("name", filter); }
                        query.getResultList();
                        em.createQuery("select u from User u where u.%s=:key".formatted("login"))
                          .setParameter("bad", filter).getResultList();
                    }
                }
                """;
        assertThat(RuleTests.checkProject(new UnknownFieldInQueryRule(), Map.of("Dao.java", source)))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("logni"));
        assertThat(RuleTests.lines(new DaoQueryParameterMismatchRule(), source)).containsExactly(10);
    }

    @Test
    public void tracksJdbcBindingAndInvertedConditions() {
        String source = """
                class Dao {
                    void run(Connection con, boolean load) {
                        String sql = "select id from users" + (load ? " where id=?" : "");
                        PreparedStatement p = con.prepareStatement(sql);
                        if (load) { p.setLong(1, 1); }
                        p.executeQuery();
                        PreparedStatement missing = con.prepareStatement(sql);
                        if (!load) { missing.setLong(1, 1); }
                        missing.executeQuery();
                    }
                }
                """;
        assertThat(RuleTests.lines(new DaoQueryParameterMismatchRule(), source)).containsExactlyInAnyOrder(8, 9);
    }

    @Test
    public void detectsIncorrectExecutionAndPositionalParametersInJdbcTemplate() {
        String source = """
                class Dao {
                    void run(JdbcTemplate jdbc, boolean byId) {
                        jdbc.update("select %s from orders".formatted("id"));
                        String sql = "update orders set total=?" + (byId ? " where id=?" : "");
                        jdbc.update(sql, 42);
                    }
                }
                """;
        assertThat(RuleTests.lines(new QueryExecutionModeRule(), source)).containsExactly(3);
        assertThat(RuleTests.lines(new DaoQueryParameterMismatchRule(), source)).containsExactly(5);
    }

    @Test
    public void abortsOnTooManyVariantsInsteadOfAssumingAnEmptyFilter() {
        assertThat(queries("""
                String sql = "delete from orders";
                if (a()) { sql += " a"; }
                if (b()) { sql += " b"; }
                if (c()) { sql += " c"; }
                if (d()) { sql += " d"; }
                if (e()) { sql += " e"; }
                jdbc.update(sql);
                """)).isEmpty();
    }

    @Test
    public void namedBindingsAreCheckedOnlyOnThePathsThatNeedThem() {
        String source = """
                class Dao {
                    void run(NamedParameterJdbcTemplate jdbc, boolean include) {
                        String sql = "delete from orders where id=1" + (include ? " and total=:total" : "");
                        Map<String, Object> correct = new HashMap<>();
                        if (include) { correct.put("total", 3); }
                        jdbc.update(sql, correct);
                        MapSqlParameterSource incorrect = new MapSqlParameterSource();
                        if (!include) { incorrect.addValue("total", 3); }
                        jdbc.update(sql, incorrect);
                    }
                }
                """;
        assertThat(RuleTests.lines(new DaoQueryParameterMismatchRule(), source)).containsExactly(9);
    }

    @Test
    public void excludesImpossibleBranchesAcrossHelpersAndEarlyReturns() {
        ScanContext context = database("""
                class Dao {
                    private String table(boolean flag) { return flag ? "users" : "orders"; }
                    void run(JdbcTemplate jdbc, boolean flag, boolean another) {
                        String column = flag ? "login" : "total";
                        jdbc.queryForList("select " + column + " from " + table(flag));
                        jdbc.queryForList("select " + column + " from " + table(another));
                        if (!flag) { throw new IllegalStateException(); }
                        jdbc.queryForList("select login from " + table(flag));
                    }
                }
                """);
        assertThat(new UnknownSqlColumnRule().checkContext(context)).extracting(Violation::line).containsExactly(6, 6);
    }

    @Test
    public void distinguishesAdditionFromStringConcatenation() {
        assertThat(queries("""
                jdbc.queryForList("select id from users where id=" + (1 + 2));
                jdbc.queryForList("select id from users where id=" + 1 + 2);
                """)).containsExactly("select id from users where id=3", "select id from users where id=12");
    }

    @Test
    public void joinsFiltersInInsertionOrderAndRespectsTheirEmptiness() {
        assertThat(queries("""
                List<String> filters = new ArrayList<>();
                if (filter) { filters.add("total>0"); }
                if (extra != null) { filters.add("id=?"); }
                String sql = "delete from orders";
                if (!filters.isEmpty()) { sql += " where " + String.join(" and ", filters); }
                jdbc.update(sql);
                """)).containsExactlyInAnyOrder("delete from orders", "delete from orders where total>0",
                        "delete from orders where id=?", "delete from orders where total>0 and id=?");
    }

    @Test
    public void mandatoryListFilterAndPrefixedStringJoinerPreventAnUnrestrictedDelete() {
        assertThat(queries("""
                List<String> filters = new LinkedList<>();
                filters.add("id=1");
                String sql = "delete from orders";
                if (!filters.isEmpty()) { sql += " where " + String.join(" and ", filters); }
                jdbc.update(sql);
                StringJoiner joined = new StringJoiner(" or ", " where (", ")");
                joined.add("id=1").add("id=2");
                jdbc.update("delete from users" + joined.toString());
                """)).containsExactly("delete from orders where id=1", "delete from users where (id=1 or id=2)");
    }

    @Test
    public void discardsUntrackedListChangesInsteadOfReusingOldKeys() {
        assertThat(queries("""
                List<String> fields = new ArrayList<>();
                fields.add("old_field");
                rewrite(fields);
                jdbc.queryForList("select " + String.join(", ", fields) + " from users");
                List<String> other = new ArrayList<>();
                other.add("missing");
                other.remove(0);
                jdbc.queryForList("select " + String.join(", ", other) + " from users");
                """)).isEmpty();
    }

    @Test
    public void checksDynamicallyJoinedJpqlWithConditionalBindings() {
        String source = """
                class Dao {
                    void run(EntityManager em, String name) {
                        List<String> fields = new ArrayList<>();
                        fields.add("u.id=:id");
                        if (name != null) { fields.add("u.login=:login"); }
                        String where = String.join(" and ", fields);
                        Query query = em.createQuery("select u from User u where " + where);
                        query.setParameter("id", 1);
                        if (name != null) { query.setParameter("wrong", name); }
                        query.getResultList();
                    }
                }
                """;
        assertThat(RuleTests.lines(new DaoQueryParameterMismatchRule(), source)).containsExactly(9);
    }
}
