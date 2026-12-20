package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DaoQueryParameterMismatchRule;
import ru.akvine.zond.rules.logical.DeleteWithoutWhereRule;
import ru.akvine.zond.rules.logical.QueryExecutionModeRule;
import ru.akvine.zond.rules.logical.UnknownFieldInQueryRule;
import ru.akvine.zond.rules.logical.UnknownSqlColumnRule;
import ru.akvine.zond.rules.support.QueryFragments;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.SqlInputChecks;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SymbolicQuery;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class SymbolicQueryPrecisionTest {
    @TempDir
    public Path directory;
    private static final DaoQueryParameterMismatchRule PARAMETERS = new DaoQueryParameterMismatchRule();

    public String source(String body) {
        return """
                @Entity class User { @Id long id; String login; }
                class Dao {
                    public void load(EntityManager em, JdbcTemplate jdbc, NamedParameterJdbcTemplate named,
                                     boolean a, boolean b, boolean c, boolean d, boolean e, boolean f,
                                     String name, Filter filter) {
                """ + body + "\n    }\n}\n";
    }

    public String filters() {
        return """
                if (a) { sql.append(" and u.id > 1"); }
                if (b) { sql.append(" and u.id > 2"); }
                if (c) { sql.append(" and u.id > 3"); }
                if (d) { sql.append(" and u.id > 4"); }
                if (e) { sql.append(" and u.id > 5"); }
                """;
    }

    public List<String> queries(String body) {
        SourceFile file = RuleTests.parse(Path.of("Dao.java"), source(body));
        return SqlSources.javaQueries(file).stream().map(SqlSources.Query::text).toList();
    }

    public String manyFilters(int count, int omitted) {
        String parameters = IntStream.range(0, count).mapToObj(index -> "boolean f" + index)
                .collect(Collectors.joining(", "));
        StringBuilder builder = new StringBuilder("class Dao { public void run(EntityManager em, ");
        builder.append(parameters).append(") {\n");
        builder.append("StringBuilder sql = new StringBuilder(\"select u from User u where 1=1\");\n");
        for (int i = 0; i < count; i++) {
            builder.append("if (f").append(i).append(") { sql.append(\" and u.id=:p").append(i).append("\"); }\n");
        }
        builder.append("Query query = em.createQuery(sql.toString());\n");
        for (int i = 0; i < count; i++) {
            if (i != omitted) {
                builder.append("if (f").append(i).append(") { query.setParameter(\"p").append(i).append("\", 42); }\n");
            }
        }
        return builder.append("query.getResultList();\n}}\n").toString();
    }

    @Test
    public void checksEveryCombinationOfFiveOptionalJdbcFiltersWithoutReportingPartialCoverage() {
        String code = source("""
                StringBuilder sql = new StringBuilder(" where 1=1");
                """ + filters() + """
                named.queryForObject("select count(*) from users u" + sql, Map.of(), Long.class);
                """);
        SourceFile file = RuleTests.parse(Path.of("Dao.java"), code);
        AnalysisRun run = new AnalysisRun(List.of(file), null, 64, false);
        MethodCallExpr call = file.nodesOf(MethodCallExpr.class).stream()
                .filter(method -> method.getNameAsString().equals("queryForObject")).findFirst().orElseThrow();
        QueryFragments model = new QueryVariants().alternatives(call.getArgument(0));
        assertThat(model.symbolic()).isTrue();
        assertThat(model.texts()).hasSize(32).contains(
                "select count(*) from users u where 1=1 and u.id > 2 and u.id > 3 and u.id > 5");
        assertThat(run.partial()).isFalse();
    }

    @Test
    public void keepsPartialCoverageWhenEitherExampleOrLengthBudgetIsExceeded() {
        for (String code : List.of(manyFilters(8, -1), manyFilters(5, -1)
                .replace("where 1=1", "where 1=1" + " ".repeat(5000)))) {
            SourceFile file = RuleTests.parse(Path.of("Dao.java"), code);
            AnalysisRun run = new AnalysisRun(List.of(file), null, 64, false);
            MethodCallExpr call = file.nodesOf(MethodCallExpr.class).stream()
                    .filter(method -> method.getNameAsString().equals("createQuery")).findFirst().orElseThrow();
            QueryFragments model = new QueryVariants().alternatives(call.getArgument(0));
            assertThat(model.variants()).isNotEmpty().hasSizeLessThanOrEqualTo(SymbolicQuery.MAX_EXAMPLES);
            assertThat(model.texts().stream().mapToInt(String::length).sum()).isLessThanOrEqualTo(QueryFragments.MAX_LENGTH);
            assertThat(run.partial()).isTrue();
        }
    }

    @Test
    public void enumeratesOnlyFreeConditionsIncludingTheSignBit() {
        QueryFragments sql = QueryFragments.text("select id").under(1L, true);
        for (int bit = 57; bit < Long.SIZE; bit++) {
            long flag = 1L << bit;
            sql = sql.under(flag, true).append(QueryFragments.text(", c" + bit)).union(sql.under(flag, false));
        }
        SymbolicQuery.Examples examples = sql.plan().expand();
        assertThat(examples.exhaustive()).isTrue();
        assertThat(examples.variants()).hasSize(128).allMatch(variant -> (variant.positive() & 1L) != 0);
    }

    @Test
    public void preservesEveryFilterInTwentyFourIndependentDecisionsWithoutExpandingTheirProduct() {
        SourceFile file = RuleTests.parse(Path.of("Dao.java"), manyFilters(24, -1));
        MethodCallExpr call = file.nodesOf(MethodCallExpr.class).stream()
                .filter(method -> method.getNameAsString().equals("createQuery")).findFirst().orElseThrow();
        QueryFragments model = new QueryVariants().alternatives(call.getArgument(0));
        assertThat(model.symbolic()).isTrue();
        assertThat(SqlInputChecks.fixedAlternatives(call.getArgument(0))).isFalse();
        List<String> texts = model.texts();
        assertThat(texts).hasSizeBetween(2, SymbolicQuery.MAX_EXAMPLES).contains("select u from User u where 1=1");
        for (int i = 0; i < 24; i++) {
            String parameter = ":p" + i;
            assertThat(texts).anyMatch(text -> text.contains(parameter));
        }
        assertThat(PARAMETERS.check(file)).isEmpty();
    }

    @Test
    public void reportsAParameterMissingFromALateFilterOnce() {
        assertThat(RuleTests.check(PARAMETERS, manyFilters(21, 19))).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains(":p19"));
    }

    @Test
    public void validatesJpqlPropertiesWithANestedMixedCondition() {
        String code = source("""
                StringBuilder sql = new StringBuilder("select u from User u where 1=1");
                """ + filters() + """
                if (a && !b && c && !d && !e) { sql.append(" and u.logni=:name"); }
                Query query = em.createQuery(sql.toString());
                if (a && !b && c && !d && !e) { query.setParameter("name", name); }
                query.getResultList();
                """);
        assertThat(RuleTests.checkProject(new UnknownFieldInQueryRule(), Map.of("Dao.java", code)))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("logni"));
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
    }

    @Test
    public void findsInvalidSqlColumnAfterOptionalFiltersAndKeepsTheValidVersionClean() {
        String code = source("""
                StringBuilder sql = new StringBuilder("select u.id from users u where 1=1");
                """ + filters() + """
                if (f) { sql.append(" and u.logni is null"); }
                jdbc.queryForList(sql.toString());
                """);
        ProjectFixture fixture = new ProjectFixture(directory)
                .write("db/migration/V1__schema.sql", "create table users(id bigint primary key, login varchar(40));")
                .source("Bad.java", code)
                .source("Good.java", code.replace("logni", "login"));
        assertThat(fixture.check(new UnknownSqlColumnRule())).extracting(issue -> issue.file().getFileName().toString())
                .containsExactly("Bad.java");
    }

    @Test
    public void excludesAnImpossibleQueryAfterAnEarlyReturn() {
        List<String> texts = queries("""
                StringBuilder sql = new StringBuilder("select u.id from users u where 1=1");
                """ + filters() + """
                if (!a || b || !c) { return; }
                if (!a || b || !c) { sql.append(" and u.ghost is null"); }
                jdbc.queryForList(sql.toString());
                """);
        assertThat(texts).isNotEmpty().allSatisfy(text -> assertThat(text)
                .contains("u.id > 1", "u.id > 3").doesNotContain("u.id > 2", "ghost"));
    }

    @Test
    public void followsBooleanCopiesNullPredicatesAndNegations() {
        String code = source("""
                StringBuilder sql = new StringBuilder("select u from User u where 1=1");
                """ + filters() + """
                boolean include = name != null && a;
                if (include == true) { sql.append(" and u.login=:login"); }
                Query query = em.createQuery(sql.toString());
                if (!(!a || Objects.isNull(name))) { query.setParameter("login", name); }
                query.getResultList();
                """);
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
        assertThat(RuleTests.check(PARAMETERS, code.replace("\"login\", name", "\"wrong\", name")))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains(":wrong"));
    }

    @Test
    public void matchesRepeatedFilterReadsAndNamedBindings() {
        String code = source("""
                StringBuilder sql = new StringBuilder("select id from orders where 1=1");
                if (filter.hasStatus()) { sql.append(" and status=:status"); }
                if (filter.getClient() != null) { sql.append(" and client=:client"); }
                if (filter.hasBank()) { sql.append(" and bank=:bank"); }
                if (filter.hasAmount()) { sql.append(" and amount=:amount"); }
                if (filter.hasDate()) { sql.append(" and created_at=:date"); }
                MapSqlParameterSource parameters = new MapSqlParameterSource();
                if (filter.hasDate()) { parameters.addValue("date", filter.getDate()); }
                if (filter.hasStatus()) { parameters.addValue("status", filter.getStatus()); }
                if (filter.hasBank()) { parameters.addValue("bank", filter.getBank()); }
                if (filter.hasAmount()) { parameters.addValue("amount", filter.getAmount()); }
                if (filter.getClient() != null) { parameters.addValue("client", filter.getClient()); }
                named.queryForList(sql.toString(), parameters);
                """);
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
        assertThat(RuleTests.check(PARAMETERS, code.replace("if (filter.hasAmount()) { parameters", "if (!filter.hasAmount()) { parameters")))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains(":amount"));
    }

    @Test
    public void matchesRepeatedJpqlFilterReads() {
        String code = source("""
                StringBuilder sql = new StringBuilder("select u from User u where 1=1");
                """ + filters() + """
                if (filter.getName() != null) { sql.append(" and u.login=:login"); }
                Query query = em.createQuery(sql.toString());
                if (Objects.nonNull(filter.getName())) { query.setParameter("login", filter.getName()); }
                query.getResultList();
                """);
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
    }

    @Test
    public void neverMixesColumnsAndTablesSelectedByTheSameFlag() {
        List<String> texts = queries("""
                String table = a ? "orders" : "users";
                String column = !a ? "login" : "total";
                StringBuilder sql = new StringBuilder("select " + column + " from " + table + " u where 1=1");
                """ + filters() + """
                jdbc.queryForList(sql.toString());
                """);
        assertThat(texts).anyMatch(text -> text.startsWith("select login from users"))
                .anyMatch(text -> text.startsWith("select total from orders"))
                .allSatisfy(text -> assertThat(text).doesNotContain("login from orders", "total from users"));
    }

    @Test
    public void preservesJoinDelimitersAndEmptinessForOptionalPredicates() {
        String code = source("""
                List<String> parts = new ArrayList<>();
                if (a) { parts.add("id=1"); }
                if (b) { parts.add("id=2"); }
                if (c) { parts.add("id=3"); }
                if (d) { parts.add("id=4"); }
                if (e) { parts.add("id=5"); }
                if (f) { parts.add("id=6"); }
                String sql = "delete from orders";
                if (!parts.isEmpty()) { sql += " where " + String.join(" and ", parts); }
                jdbc.update(sql);
                """);
        assertThat(RuleTests.check(new DeleteWithoutWhereRule(), code)).hasSize(1);
        assertThat(RuleTests.check(new DeleteWithoutWhereRule(), code.replace("jdbc.update(sql);",
                "if (parts.isEmpty()) { return; } jdbc.update(sql);"))).isEmpty();
    }

    @Test
    public void formattedStatementUsesTheCorrectExecutionApi() {
        String code = source("""
                StringBuilder sql = new StringBuilder("1=1");
                """ + filters() + """
                jdbc.update("select u.id from users u where %s".formatted(sql.toString()));
                """);
        assertThat(RuleTests.check(new QueryExecutionModeRule(), code)).extracting(Violation::line).hasSize(1);
    }

    @Test
    public void neverInventsKnownTextForUnknownSuffixesOrEscapingBuilders() {
        String sql = "StringBuilder sql = new StringBuilder(\"delete from users u where 1=1\");\n" + filters();
        assertThat(queries(sql + "sql.append(name); jdbc.update(sql.toString());")).isEmpty();
        assertThat(queries(sql + "rewrite(sql); jdbc.update(sql.toString());")).isEmpty();
    }

    @Test
    public void evaluatesJpaParameterNamesUnderTheSameConditionAsPlaceholders() {
        String code = source("""
                StringBuilder sql = new StringBuilder("select u from User u where 1=1");
                """ + filters() + """
                sql.append(f ? " and u.login=:login" : " and u.id=:id");
                String key = !f ? "id" : "login";
                em.createQuery(sql.toString()).setParameter(key, 1).getResultList();
                """);
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
        assertThat(RuleTests.check(PARAMETERS, code.replace("\"id\" : \"login\"", "\"id\" : \"loign\"")))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains(":loign"));
    }

    @Test
    public void resolvesConditionalMapKeysAndLeavesUnrelatedBranchesUnknown() {
        String code = source("""
                String sql = "select id from users where " + (a ? "id=:id" : "login=:login");
                named.queryForList(sql, Map.of(a ? "id" : "login", 123));
                """);
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
        assertThat(RuleTests.check(PARAMETERS, code.replace("Map.of(a", "Map.of(b"))).isEmpty();
        assertThat(RuleTests.check(PARAMETERS, code.replace("\"login\", 123", "\"logni\", 123")))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains(":login"));
    }

    @Test
    public void keepsIntegerPositionsDistinctFromNamesAndSkipsUnknownKeys() {
        String code = source("""
                String sql = "from User u where " + (a ? "u.id=?1" : "u.login=?2");
                em.createQuery(sql).setParameter(a ? 1 : 2, 1).getResultList();
                em.createQuery("from User u where u.id=:x").setParameter(name, 2).getResultList();
                """);
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
    }

    @Test
    public void checksConditionalPositionsOnJpqlBindings() {
        String code = source("""
                StringBuilder sql = new StringBuilder("select u from User u where 1=1");
                """ + filters() + """
                sql.append(" and u.id=?1");
                if (!f) { sql.append(" and u.id<>?2"); }
                int key = f ? 1 : 2;
                Query query = em.createQuery(sql.toString());
                if (!f) { query.setParameter(1, 7); }
                query.setParameter(key, 1).getResultList();
                """);
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
        assertThat(RuleTests.check(PARAMETERS, code.replace("f ? 1 : 2", "f ? 1 : 3")))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("?3"));
    }

    @Test
    public void matchesJdbcArrayLengthsToTheCorrespondingQueryBranch() {
        String code = source("""
                StringBuilder sql = new StringBuilder("select u.id from users u where 1=1");
                """ + filters() + """
                if (f) { sql.append(" and u.login=?"); }
                Object[] values = f ? new Object[]{name} : new Object[0];
                jdbc.queryForList(sql.toString(), values);
                """);
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
        assertThat(RuleTests.check(PARAMETERS, code.replace("new Object[]{name}", "new Object[]{name, name}")))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("передано значений — 2"));
    }

    @Test
    public void comparesConditionalListAdditionsWithoutReadingTheBoundValues() {
        String code = source("""
                StringBuilder sql = new StringBuilder("select u.id from users u where 1=1");
                List<Object> params = new ArrayList<>();
                if (a) { sql.append(" and u.id>?"); params.add(first()); }
                if (b) { sql.append(" and u.id>?"); params.add(second()); }
                if (c) { sql.append(" and u.id>?"); params.add(third()); }
                if (d) { sql.append(" and u.id>?"); params.add(fourth()); }
                if (e) { sql.append(" and u.id>?"); params.add(fifth()); }
                if (f) { sql.append(" and u.id>?"); params.add(sixth()); }
                jdbc.queryForList(sql.toString(), params.toArray());
                """);
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
        String missing = code.replace("params.add(sixth());", "");
        assertThat(RuleTests.check(PARAMETERS, missing)).hasSize(1);
        assertThat(RuleTests.check(PARAMETERS, missing.replace("params.toArray()", "params.toArray(new Object[0])"))).hasSize(1);
        assertThat(RuleTests.check(PARAMETERS, missing.replace("jdbc.queryForList", "mutate(params); jdbc.queryForList"))).isEmpty();
    }

    @Test
    public void preservesADeeplyNestedMixedBranchAndItsOpposite() {
        String code = source("""
                StringBuilder sql = new StringBuilder("select u from User u where 1=1");
                """ + filters() + """
                if (!a && b && !c && d && !e && f) { sql.append(" and u.login=:login"); }
                Query query = em.createQuery(sql.toString());
                if (!(a || !b || c || !d || e || !f)) { query.setParameter("login", name); }
                query.getResultList();
                """);
        assertThat(RuleTests.check(PARAMETERS, code)).isEmpty();
        assertThat(RuleTests.check(PARAMETERS, code.replace("\"login\", name", "\"wrong\", name")))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains(":wrong"));
    }

    @Test
    public void boundsTheNumberOfStoredExamplesAndRejectsOversizedReplacements() {
        QueryFragments model = QueryFragments.text("select * from users where 1=1");
        for (int i = 0; i < 50; i++) {
            long flag = 1L << i;
            QueryFragments addition = QueryFragments.text(" and id=" + i).under(flag, true)
                    .union(QueryFragments.EMPTY.under(flag, false));
            model = model.append(addition);
        }
        assertThat(model.symbolic()).isTrue();
        List<String> examples = model.texts();
        assertThat(examples).hasSizeBetween(2, SymbolicQuery.MAX_EXAMPLES);
        assertThat(examples.stream().mapToInt(String::length).sum()).isLessThanOrEqualTo(QueryFragments.MAX_LENGTH);
        String overflow = "x".repeat(QueryFragments.MAX_LENGTH + 1);
        assertThat(model.transform(ignored -> overflow).texts()).isEmpty();
    }

    @Test
    public void excludesMutuallyExclusiveIntegerRangesAndSwitchArms() {
        String code = """
                class Dao {
                    public void search(JdbcTemplate jdbc, int mode) {
                        String column = mode < 3 ? "login" : "total";
                        String table = mode >= 3 ? "orders" : "users";
                        jdbc.queryForList("select " + column + " from " + table);
                        String bySwitch = switch (mode) { case 1, 2 -> "login"; default -> "total"; };
                        String byCondition = mode == 1 || mode == 2 ? "users" : "orders";
                        jdbc.queryForList("select " + bySwitch + " from " + byCondition);
                    }
                }
                """;
        List<SqlSources.Query> queries = SqlSources.javaQueries(RuleTests.parse(Path.of("Dao.java"), code));
        assertThat(queries).extracting(SqlSources.Query::text).containsExactlyInAnyOrder(
                "select login from users", "select total from orders", "select login from users", "select total from orders");
    }

    @Test
    public void correlatesEnumAndStringSelectorsWithDefaultSwitchArms() {
        String code = """
                enum Kind { USER, ORDER }
                class Dao {
                    public void search(JdbcTemplate jdbc, Kind kind, String field) {
                        String table = switch (kind) { case USER -> "users"; default -> "orders"; };
                        String column = kind != Kind.USER ? "total" : "login";
                        jdbc.queryForList("select " + column + " from " + table);
                        String selected = switch (field) { case "login" -> "login"; default -> "total"; };
                        String target = "login".equals(field) ? "users" : "orders";
                        jdbc.queryForList("select " + selected + " from " + target);
                    }
                }
                """;
        List<SqlSources.Query> queries = SqlSources.javaQueries(RuleTests.parse(Path.of("Dao.java"), code));
        assertThat(queries).extracting(SqlSources.Query::text).containsExactlyInAnyOrder(
                "select login from users", "select total from orders", "select login from users", "select total from orders");
    }

    @Test
    public void sharedNodesDoNotTriggerRecursiveComparisonOrExponentialTraversal() {
        QueryFragments initial = QueryFragments.text("select id from users");
        for (int i = 0; i < 10; i++) {
            long flag = 1L << i;
            initial = initial.under(flag, true).append(QueryFragments.text(" ")).union(initial.under(flag, false));
        }
        QueryFragments shared = initial;
        for (int i = 10; i < 60; i++) {
            long flag = 1L << i;
            shared = shared.under(flag, true).union(shared.under(flag, false));
        }
        assertThat(shared.symbolic()).isTrue();
        assertThat(shared.plan().hashCode()).isEqualTo(shared.plan().hashCode());
        assertThat(shared.texts()).isNotEmpty().allMatch(text -> text.strip().equals("select id from users"));
    }

    @Test
    public void canHandleMyBatisConditionalFragmentsWithoutDroppingTheWholeStatement() {
        ProjectFixture project = new ProjectFixture(directory).write("src/main/resources/mapper/UsersMapper.xml", """
                <mapper namespace="Users">
                  <select id="search">select id from users
                    <where>
                      <if test="a != null">AND id = #{a}</if>
                      <if test="b != null">AND id = #{b}</if>
                      <if test="c != null">AND id = #{c}</if>
                      <if test="d != null">AND id = #{d}</if>
                      <if test="e != null">AND login = #{e}</if>
                    </where>
                  </select>
                </mapper>
                """);
        assertThat(SqlSources.of(project.context())).extracting(SqlSources.Query::text)
                .anyMatch(text -> text.contains("login = ?")).noneMatch(text -> text.contains("WHERE AND"));
    }
}
