package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.logical.DeleteWithoutWhereRule;
import ru.akvine.zond.rules.logical.EmptyJdbcBatchRule;
import ru.akvine.zond.rules.logical.UpdateWithoutWhereRule;
import ru.akvine.zond.rules.performance.BatchOutsideTransactionRule;
import ru.akvine.zond.rules.performance.JdbcUrlWithoutBatchRewriteRule;
import ru.akvine.zond.rules.performance.UntypedBatchParametersRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class BatchCardinalityPrecisionTest {
    @Test
    public void oneEmptyParameterSetExecutesOnceWithoutBindingNulls(@TempDir Path root) {
        ProjectFixture app = mysql(root, """
                import java.util.Map;
                import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
                public class Warehouse {
                    public void insert(NamedParameterJdbcTemplate template) {
                        template.batchUpdate("UPDATE batch SET processed = 1", new Map[] { Map.of() });
                    }
                }
                """);
        assertThat(new EmptyJdbcBatchRule().check(app.context().sources().getFirst())).isEmpty();
        assertThat(app.check(new UntypedBatchParametersRule())).isEmpty();
        assertThat(app.check(new BatchOutsideTransactionRule())).isEmpty();
        assertThat(app.check(new JdbcUrlWithoutBatchRewriteRule())).isEmpty();
    }

    @Test
    public void emptyInputsReachNeitherParameterBindingNorBatchExecution(@TempDir Path root) {
        String code = """
                class Warehouse {
                    public void write(NamedParameterJdbcTemplate named, JdbcTemplate jdbc, String sql, KeyHolder holder) {
                        named.batchUpdate(sql, new SqlParameterSource[0], holder);
                        named.batchUpdate(sql, new SqlParameterSource[] {}, holder, new String[] {"id"});
                        named.batchUpdate(sql, SqlParameterSourceUtils.createBatch(Collections.emptyList()));
                        jdbc.batchUpdate(sql, List.of());
                        List<Object[]> rows = Collections.emptyList();
                        jdbc.batchUpdate(sql, rows, new int[] {Types.INTEGER});
                        jdbc.batchUpdate(sql, List.<Object[]>of(new Object[] {7}));
                        jdbc.batchUpdate(sql, Collections.singletonList(new Object[] {1}));
                    }
                }
                """;
        ProjectFixture app = mysql(root, code);
        assertThat(RuleTests.lines(new EmptyJdbcBatchRule(), code)).containsExactly(3, 4, 5, 6, 8);
        assertThat(app.check(new UntypedBatchParametersRule())).isEmpty();
        assertThat(app.check(new BatchOutsideTransactionRule())).isEmpty();
        assertThat(app.check(new JdbcUrlWithoutBatchRewriteRule())).isEmpty();
    }

    @Test
    public void aSingleNullableRowCanStillNeedAnExplicitSqlType(@TempDir Path root) {
        ProjectFixture app = mysql(root, """
                class Warehouse {
                    public void write(NamedParameterJdbcTemplate named, JdbcTemplate jdbc, Object value) {
                        Map[] one = { Collections.singletonMap("id", value) };
                        named.batchUpdate("insert into t values (:id)", one);
                        List<Object[]> row = Collections.singletonList(new Object[] {null});
                        jdbc.batchUpdate("insert into t values (?)", row);
                    }
                }
                """);
        assertThat(app.lines(new UntypedBatchParametersRule())).containsExactly("Warehouse.java:4", "Warehouse.java:6");
        assertThat(app.check(new BatchOutsideTransactionRule())).isEmpty();
        assertThat(app.check(new JdbcUrlWithoutBatchRewriteRule())).isEmpty();
    }

    @Test
    public void sizeOfAnArrayProvidedToToArrayDoesNotDescribeTheRows(@TempDir Path root) {
        ProjectFixture app = mysql(root, """
                class Warehouse {
                    public void write(String sql, NamedParameterJdbcTemplate named, List<Map<String,Object>> input) {
                        named.batchUpdate(sql, input.toArray(new Map[0]));
                        Map[] rows = new Map[0];
                        rows = input.toArray(Map[]::new);
                        named.batchUpdate(sql, rows);
                        named.batchUpdate(sql, new Map[] { Map.of(), Map.of() });
                    }
                }
                """);
        assertThat(new EmptyJdbcBatchRule().check(app.context().sources().getFirst())).isEmpty();
        assertThat(app.lines(new BatchOutsideTransactionRule()))
                .containsExactly("Warehouse.java:3", "Warehouse.java:6", "Warehouse.java:7");
        assertThat(app.check(new JdbcUrlWithoutBatchRewriteRule())).hasSize(1);
    }

    @Test
    public void aMapArrayPassedAsVarargsIsNotOneMap(@TempDir Path root) {
        ProjectFixture app = mysql(root, """
                class Warehouse {
                    public void write(NamedParameterJdbcTemplate jdbc, Map[] incoming, String sql) {
                        jdbc.batchUpdate(sql, SqlParameterSourceUtils.createBatch(incoming));
                        jdbc.batchUpdate(sql, SqlParameterSourceUtils.createBatch(Map.of("k", "v")));
                        jdbc.batchUpdate(sql, incoming);
                    }
                }
                """);
        assertThat(app.lines(new BatchOutsideTransactionRule())).containsExactly("Warehouse.java:3", "Warehouse.java:5");
    }

    @Test
    public void unrelatedApisAndUnresolvedArrayLengthsDoNotProveAnEmptyBatch() {
        String source = """
                class Warehouse {
                    public void write(NamedParameterJdbcTemplate named, String query, int n) {
                        named.batchUpdate(query, new Map[n]);
                        named.batchUpdate(query, new Map[0]);
                    }
                }
                """;
        EmptyJdbcBatchRule rule = new EmptyJdbcBatchRule();
        assertThat(RuleTests.lines(rule, source)).containsExactly(4);
        assertThat(RuleTests.lines(rule, source.replace("NamedParameterJdbcTemplate", "vendor.NamedParameterJdbcTemplate")))
                .isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("NamedParameterJdbcTemplate", "BulkWriter"))).isEmpty();
    }

    @Test
    public void unrestrictedWriteRequiresAtLeastOneRow() {
        String source = """
                class Warehouse {
                    public void ship(NamedParameterJdbcTemplate named, JdbcTemplate jdbc) {
                        named.batchUpdate("UPDATE batch SET processed = 1", new Map[0]);
                        named.batchUpdate("UPDATE batch SET processed = 1", new Map[] { Map.of() });
                        jdbc.batchUpdate("DELETE FROM batch", Collections.emptyList());
                        jdbc.batchUpdate("DELETE FROM batch", Collections.singletonList(new Object[0]));
                        final String table = " batch";
                        named.batchUpdate("DELETE FROM" + table, new Map[0]);
                        named.batchUpdate("DELETE FROM" + table, new Map[] { Map.of() });
                    }
                }
                """;
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), source)).containsExactly(4);
        assertThat(RuleTests.lines(new DeleteWithoutWhereRule(), source)).containsExactly(6, 9);
        assertThat(RuleTests.lines(new EmptyJdbcBatchRule(), source)).containsExactly(3, 5, 8);
    }

    @Test
    public void receiverWithAnUnrelatedContractIsNotASpringTemplate(@TempDir Path root) {
        ProjectFixture app = mysql(root, """
                import vendor.NamedParameterJdbcTemplate;
                class Warehouse {
                    public void save(NamedParameterJdbcTemplate jdbc, String query, Map[] input) {
                        jdbc.batchUpdate(query, input);
                        jdbc.batchUpdate(query, new Map[0]);
                    }
                }
                """);
        assertThat(app.check(new BatchOutsideTransactionRule())).isEmpty();
        assertThat(app.check(new UntypedBatchParametersRule())).isEmpty();
        assertThat(app.check(new JdbcUrlWithoutBatchRewriteRule())).isEmpty();
    }

    private ProjectFixture mysql(Path root, String source) {
        return new ProjectFixture(root)
                .write("src/main/resources/application.properties", "spring.datasource.url=jdbc:mysql://db/app\n")
                .source("Warehouse.java", source);
    }
}
