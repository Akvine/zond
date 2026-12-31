package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.ListLoadedForCountRule;
import ru.akvine.zond.rules.performance.RepeatedQueryAcrossCallsRule;
import ru.akvine.zond.rules.performance.RepeatedQueryInMethodRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class JdbcClientUsagePrecisionTest {
    private static final String STORE = """
            import java.util.*;
            import org.springframework.jdbc.core.*;
            import org.springframework.jdbc.core.namedparam.*;
            import org.springframework.jdbc.core.simple.JdbcClient;
            class Orders {
                JdbcTemplate jdbc;
                JdbcClient client;
                JdbcClient other;
                NamedParameterJdbcTemplate named;
                static final String SQL = "select amount from orders where id = :id";
                static final String BATCH = "select amount from orders where id in (:ids)";
                public void run(List<Long> ids, long id, long alternate, boolean enabled) {
                    %s
                }
                public long amount(long key) {return client.sql(SQL).param("id", key).query(Long.class).single();}
                public long repeated(long key) {return client.sql(SQL).param("id", key).query(Long.class).single();}
                public void consume(java.sql.ResultSet rows) throws java.sql.SQLException {rows.getLong(1);}
                public long map(java.sql.ResultSet rows, int pos) throws java.sql.SQLException {return rows.getLong(1);}
            }
            """;
    private static final String READ = "client.sql(SQL).param(\"id\", id).query(Long.class).single();";
    private static final String LOOP = """
            for (int i = 0; i < ids.size(); i += 32) {
                List<Long> chunk = ids.subList(i, Math.min(i + 32, ids.size()));
                %s
            }
            """;

    public static List<Violation> scan(ProjectRule rule, String body) {
        return RuleTests.checkProject(rule, Map.of("Orders.java", STORE.formatted(body)));
    }

    public static List<Violation> loop(String body) {
        return scan(new RepositoryCallInLoopRule(), body);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "query(Long.class).set();", "query(Long.class).list();", "query(Long.class).stream();",
            "query().singleColumn();", "query().listOfRows();", "query().optionalValue();",
            "query().rowSet();", "query().singleValue();", "query().singleRow();", "query(Long.class).optional();",
            "query((RowCallbackHandler) r -> {r.getLong(1);});", "query(r -> {r.next();return r.getLong(1);});",
            "query(this::consume);", "query(this::map).list();", "update();"
    })
    public void detectsTheExecutionAfterBindingAndConfiguration(String operation) {
        String body = """
                for (long key : ids) {
                    JdbcClient.StatementSpec statement = client.sql(SQL).withFetchSize(20).withQueryTimeout(5);
                    JdbcClient.StatementSpec alias = statement.param("id", key);
                    alias.%s
                }
                """;
        assertThat(loop(body.formatted(operation))).hasSize(1);
    }

    @Test
    public void buildingAQueryDoesNotExecuteIt() {
        String body = """
                for (long key : ids) {
                    JdbcClient.StatementSpec statement = client.sql(SQL).param("id", key);
                    RowMapper<Long> mapper = (r,i) -> r.getLong(1);
                    statement.query();
                    statement.query(Long.class);
                    statement.query(mapper);
                    statement.query(this::map);
                    JdbcClient.MappedQuerySpec<Long> first = statement.query((r,i) -> r.getLong(1));
                    JdbcClient.ResultQuerySpec second = statement.query();
                }
                """;
        assertThat(loop(body)).isEmpty();
        assertThat(loop(body.replace("second = statement.query();", "second = statement.query(); first.list(); second.singleRow();")))
                .hasSize(2);
        String vendor = STORE.formatted("for (long key : ids) { " + READ + " }")
                .replace("org.springframework.jdbc.core.simple.JdbcClient", "vendor.JdbcClient");
        assertThat(RuleTests.check(new RepositoryCallInLoopRule(), vendor)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "client.sql(BATCH).param(\"ids\", GROUP).query(Long.class).list();",
            "client.sql(BATCH).params(Map.of(\"ids\", GROUP)).query().listOfRows();",
            "JdbcClient.StatementSpec stmt=client.sql(BATCH);stmt.param(\"ids\", GROUP);stmt.query(Long.class).set();",
            "named.queryForList(BATCH, Map.of(\"ids\", GROUP), Long.class);",
            "named.queryForList(BATCH, new MapSqlParameterSource().addValue(\"ids\", GROUP), Long.class);"
    })
    public void bindsOnlyTheParameterUsedForTheCurrentBatch(String operation) {
        for (String all : List.of("chunk", "Set.copyOf(chunk)", "new ArrayList<>(chunk)",
                "chunk.stream().distinct().toList()", "chunk.stream().map(Long::valueOf).toList()")) {
            assertThat(loop(LOOP.formatted(operation.replace("GROUP", all)))).as(all).isEmpty();
        }
        for (String one : List.of("ids.subList(0, 1)", "List.of(chunk.getFirst())",
                "chunk.stream().limit(1).toList()", "chunk.stream().map(i -> 5L).toList()")) {
            assertThat(loop(LOOP.formatted(operation.replace("GROUP", one)))).as(one).hasSize(1);
        }
        assertThat(loop(LOOP.formatted(operation.replace("GROUP", "chunk").replace("\"ids\"", "\"notUsed\"")))).hasSize(1);
        assertThat(loop(LOOP.formatted(operation.replace("GROUP", "chunk")).replace("32", "1"))).hasSize(1);
    }

    @Test
    public void namedBindingsFollowUpdatesThroughAliasesBeforeExecution() {
        String body = LOOP.formatted("""
                JdbcClient.StatementSpec stmt = client.sql(BATCH).param("ids", chunk);
                JdbcClient.StatementSpec alias = stmt;
                alias.param("ids", List.of(id));
                stmt.query(Long.class).list();
                """);
        assertThat(loop(body)).hasSize(1);
        assertThat(loop(body.replace("List.of(id)", "chunk"))).isEmpty();
        assertThat(loop(body.replace("alias.param", "if (enabled) {alias.param").replace("List.of(id));", "List.of(id));}")))
                .hasSize(1);
        String late = body.replace("alias.param(\"ids\", List.of(id));", "")
                .replace("stmt.query(Long.class).list();", "stmt.query(Long.class).list(); alias.param(\"ids\", List.of(id));");
        assertThat(loop(late)).isEmpty();
    }

    @Test
    public void comparesParametersAndQueryVersionsLocallyAndAcrossMethods() {
        RepeatedQueryInMethodRule direct = new RepeatedQueryInMethodRule();
        RepeatedQueryAcrossCallsRule nested = new RepeatedQueryAcrossCallsRule();
        String other = """
                JdbcClient.StatementSpec statement = client.sql(SQL);
                statement.param("id", id);
                statement.query(Long.class).single();
                """;
        assertThat(scan(direct, READ + other)).singleElement().satisfies(finding ->
                assertThat(finding.message()).doesNotContain("select amount", "where id"));
        assertThat(scan(direct, READ + other.replace("id);", "alternate);"))).isEmpty();
        assertThat(scan(direct, READ + other.replace("client.", "other."))).isEmpty();
        assertThat(scan(direct, READ + other.replace("statement.param", "publish(statement);statement.param"))).isEmpty();
        assertThat(scan(direct, READ + "client.sql(\"update orders set amount=0\").update();" + other)).isEmpty();
        assertThat(scan(direct, "if(enabled){" + READ + "}else{" + READ + "}")).isEmpty();
        assertThat(scan(nested, "amount(id); repeated(id);")).hasSize(1);
        assertThat(scan(nested, "amount(id); repeated(alternate);")).isEmpty();
        assertThat(scan(nested, "amount(id); client.sql(\"delete from orders\").update(); repeated(id);")).isEmpty();
    }

    @Test
    public void separatesDriverFetchSizeFromLimitsForTheSameQuery() throws Exception {
        String sql = "select id from orders";
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:fetchWindow")) {
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            JdbcClient client = JdbcClient.create(jdbc);
            jdbc.execute("create table orders as select x as id from system_range(1,48)");
            JdbcClient.StatementSpec limited = client.sql(sql);
            JdbcClient.StatementSpec unlimited = client.sql(sql).withFetchSize(3);
            limited.withMaxRows(3);
            assertThat(limited.query(Long.class).list()).hasSize(3);
            assertThat(unlimited.query().listOfRows()).hasSize(48);
            assertThat(client.sql(sql).withMaxRows(0).query(Long.class).list()).isEmpty();
        }
        for (String query : List.of("query(Long.class).list()", "query(Long.class).set()",
                "query().listOfRows()", "query().singleColumn()")) {
            String setup = "JdbcClient.StatementSpec stmt = client.sql(\"" + sql + "\");";
            String finish = "int count = stmt." + query + ".size();";
            ListLoadedForCountRule rule = new ListLoadedForCountRule();
            assertThat(RuleTests.check(rule, STORE.formatted(setup + "stmt.withFetchSize(3);" + finish))).hasSize(1);
            assertThat(RuleTests.check(rule, STORE.formatted(setup + "stmt.withMaxRows(3);" + finish))).isEmpty();
            assertThat(RuleTests.check(rule, STORE.formatted(setup + finish + "stmt.withMaxRows(3);"))).hasSize(1);
            assertThat(RuleTests.check(rule, STORE.formatted(setup + "client.sql(SQL).withMaxRows(3);" + finish))).hasSize(1);
        }
    }

    @Test
    public void capturesTheScalarAtParameterBindingInsteadOfExecution() {
        RepeatedQueryInMethodRule rule = new RepeatedQueryInMethodRule();
        String bind = "statement.param(\"id\", id);";
        String start = "long original=id;JdbcClient.StatementSpec statement=client.sql(SQL);" + bind;
        String fetch = "statement.query(Long.class).single();";
        String change = "id++;";
        assertThat(scan(rule, start + fetch + change + fetch)).hasSize(1);
        assertThat(scan(rule, start + change + fetch + fetch)).hasSize(1);
        assertThat(scan(rule, start + change + fetch + bind + fetch)).isEmpty();
        assertThat(scan(rule, start + change + fetch + READ)).isEmpty();
        assertThat(scan(rule, start + fetch + change + READ.replace(", id)", ", original)"))).hasSize(1);
        assertThat(scan(rule, start + fetch + "id += 2;" + bind + fetch)).isEmpty();
        assertThat(scan(rule, start + fetch + "id = alternate;" + bind + fetch)).isEmpty();
    }

    @Test
    public void keepsOnlyPathsWithTheSameBindingAndNoDatabaseWrite() {
        RepeatedQueryInMethodRule rule = new RepeatedQueryInMethodRule();
        String bind = "stmt.param(\"id\", id);";
        String replace = "alias.param(\"id\", alternate);";
        String read = "stmt.query(Long.class).list();";
        String start = "JdbcClient.StatementSpec stmt=client.sql(SQL);JdbcClient.StatementSpec alias=stmt;" + bind + read;
        String write = "client.sql(\"update orders set amount=42\").update();";
        assertThat(scan(rule, start + "if(enabled){" + replace + "}" + read)).hasSize(1);
        assertThat(scan(rule, start + "if(enabled){" + replace + "}else{" + replace + "}" + read)).isEmpty();
        assertThat(scan(rule, start + "if(enabled){" + write + "}else{" + replace + "}" + read)).isEmpty();
        assertThat(scan(rule, start + "if(enabled){" + bind + "}else{" + bind + "}" + read)).hasSize(1);
        assertThat(scan(rule, start + "if(enabled){" + replace + "}if(enabled){" + read + "}")).isEmpty();
        assertThat(scan(rule, start + "if(enabled){" + replace + "}if(!enabled){" + read + "}")).hasSize(1);
    }
}
