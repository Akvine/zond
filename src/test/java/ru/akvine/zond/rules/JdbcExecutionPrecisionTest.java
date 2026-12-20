package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.flow.JdbcCallbackContracts;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.support.CallGraph;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class JdbcExecutionPrecisionTest {
    @Test
    public void verifiesProjectionAndNullAssumptionsAgainstAnActualCursor() throws SQLException {
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:");
             Statement statement = db.createStatement()) {
            statement.execute("create table ledger (id integer primary key)");
            try (ResultSet cursor = statement.executeQuery(
                    "select count(*) as n, max(id) as last_id, coalesce(max(id), 0) as checked from ledger")) {
                assertThat(cursor.next()).isTrue();
                assertThat(cursor.getMetaData().getColumnCount()).isEqualTo(3);
                assertThat(cursor.getInt("n")).isZero();
                assertThat(cursor.wasNull()).isFalse();
                assertThat(cursor.getObject("last_id", Integer.class)).isNull();
                assertThrows(NullPointerException.class, () -> cursor.getObject(2, Integer.class).intValue());
                assertThat(cursor.getInt("checked")).isZero();
                assertThat(cursor.wasNull()).isFalse();
                assertThrows(SQLException.class, () -> cursor.getInt("invoice_id"));
                assertThrows(SQLException.class, () -> cursor.getInt(4));
                assertThrows(SQLException.class, () -> cursor.getInt(0));
            }
        }
    }

    @Test
    public void usesExtractorResultOnlyWhenAllReturnPathsForwardTheSameCallback() {
        String source = """
                class Storage {
                    JdbcTemplate jdbc;
                    @Nullable public List<String> select(String sql, ResultSetExtractor<List<String>> mapper) {
                        return jdbc.query(sql, mapper);
                    }
                    @Nullable public List<String> optional(String sql, ResultSetExtractor<List<String>> mapper) {
                        if (sql == null) { return null; }
                        return jdbc.query(sql, mapper);
                    }
                    public void run() {
                        List<String> items = select("select name from t", rs -> {
                            List<String> values = new ArrayList<>();
                            while (rs.next()) { values.add(rs.getString(1)); }
                            return values;
                        });
                        items.isEmpty();
                        List<String> nullable = select("select name from t", rs -> {
                            if (!rs.next()) { return null; }
                            return List.of(rs.getString(1));
                        });
                        nullable.isEmpty();
                        List<String> absent = optional("select name from t", rs -> new ArrayList<>());
                        absent.isEmpty();
                    }
                }
                """;
        List<SourceFile> project = RuleTests.project(Map.of("Storage.java", source));
        CallGraph graph = CallGraph.of(project);
        List<MethodCallExpr> wrappers = project.getFirst().nodesOf(MethodCallExpr.class).stream()
                .filter(call -> !graph.targetsOf(call).isEmpty()).toList();
        assertThat(wrappers).hasSize(3);
        assertThat(wrappers).extracting(call -> JdbcCallbackContracts.nonNull(call, graph.targetsOf(call).getFirst()))
                .containsExactly(true, false, false);
        assertThat(new PossibleNullDereferenceRule().checkProject(project))
                .extracting(Violation::line).containsExactly(21, 23);
    }

    @Test
    public void aBulkStepDoesNotSuppressAnActualPerItemRead() {
        String source = """
                class Batch {
                    JdbcTemplate jdbc;
                    public void consume(List<Long> ids, int page, List<PreparedStatement> commands) {
                        for (PreparedStatement command : commands) { command.executeBatch(); }
                        for (int first = 0; first < ids.size(); first += page) {
                            List<Long> chunk = ids.subList(first, Math.min(first + page, ids.size()));
                            jdbc.update("update t set state = 2 where id in (?)", chunk);
                            for (long id : chunk) {
                                jdbc.queryForObject("select total from t where id = ?", Long.class, id);
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), source)).containsExactly(9);
    }

    @Test
    public void aDeferredGaugeDoesNotRunDuringRegistration() {
        String source = """
                class Metrics {
                    JdbcTemplate jdbc;
                    public void emit(List<String> labels) {
                        labels.forEach(label -> Gauge.builder(label, () -> load()).register(registry));
                        labels.forEach(label -> record(label, load()));
                    }
                    private int load() { return jdbc.queryForObject("select count(*) from t", Integer.class); }
                }
                """;
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), source)).containsExactly(5);
    }
}
