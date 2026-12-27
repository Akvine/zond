package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import accuracy.ReceiptRows;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DaoQueryParameterMismatchRule;
import ru.akvine.zond.rules.logical.EmptyJdbcBatchRule;

public class JdbcBatchSetterPrecisionTest {
    private static final Path FILE = Path.of("src/test/java/accuracy/ReceiptRows.java");
    private final SingleConnectionDataSource database = new SingleConnectionDataSource("jdbc:h2:mem:", true);
    private final JdbcTemplate jdbc = new JdbcTemplate(database);
    private final ReceiptRows rows = new ReceiptRows(jdbc);

    @BeforeEach
    public void prepare() {
        jdbc.execute("create table receipt (id int primary key, total int not null)");
    }

    @AfterEach
    public void release() {
        database.destroy();
    }

    @Test
    public void anonymousSettersAndEmptyBatchesMatchExecutionOnTheDatabase() throws IOException {
        assertThat(rows.noRows()).isEmpty();
        assertThatThrownBy(rows::missingTotal).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(rows::shiftedIndex).isInstanceOf(DataAccessException.class);
        assertThat(rows.totals().length).isOne();
        assertThat(totals()).containsExactly(10, 20);

        String source = Files.readString(FILE);
        assertThat(RuleTests.lines(new EmptyJdbcBatchRule(), source))
                .containsExactly(line(source, "return template.batchUpdate(INSERT, rows)"));
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), source))
                .filteredOn(issue -> issue.line() < line(source, "public void repeatedAmount()"))
                .hasSize(2).extracting(Violation::message).satisfiesExactly(
                        missing -> assertThat(missing).contains("?2"),
                        extra -> assertThat(extra).contains("?0"));
    }

    @Test
    public void ignoresAnUnrelatedCallbackAndAnInterruptibleSetter() {
        String source = """
                import org.springframework.jdbc.core.JdbcTemplate;
                class BatchPreparedStatementSetter {}
                class Client {
                    public void insert(JdbcTemplate jdbc) {
                        jdbc.batchUpdate("insert into t values(?,?)", new BatchPreparedStatementSetter() {
                            public int getBatchSize() { return 0; }
                            public void setValues(PreparedStatement p, int index) { p.setInt(3, index); }
                        });
                        jdbc.batchUpdate("insert into t values(?,?)", new InterruptibleBatchPreparedStatementSetter() {
                            public int getBatchSize() { return 2; }
                            public boolean isBatchExhausted(int i) { return true; }
                            public void setValues(PreparedStatement p, int index) { }
                        });
                    }
                }
                """;
        assertThat(RuleTests.lines(new EmptyJdbcBatchRule(), source)).isEmpty();
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), source)).isEmpty();
    }

    @Test
    public void usesTheActualSetterSignatureAndAvoidsGuessingThroughEscapes() {
        String source = """
                import java.sql.PreparedStatement;
                import org.springframework.jdbc.core.*;
                class Client {
                    public void insert(JdbcTemplate jdbc, int count) {
                        BatchPreparedStatementSetter rows = new BatchPreparedStatementSetter() {
                            public int getBatchSize() { return count; }
                            public void setValues(PreparedStatement p, long index) { p.setLong(2, index); }
                            public void setValues(PreparedStatement p, int index) { p.setInt(1, index); }
                        };
                        jdbc.batchUpdate("insert into t values(?,?)", rows);
                        jdbc.batchUpdate("insert into t values(?,?)", new BatchPreparedStatementSetter() {
                            public int getBatchSize() { return 2; }
                            public void setValues(PreparedStatement p, int i) { external(p, i); }
                        });
                    }
                }
                """;
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), source)).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("?2"));
        assertThat(RuleTests.lines(new EmptyJdbcBatchRule(), source)).isEmpty();
    }

    private List<Integer> totals() {
        return jdbc.queryForList("select total from receipt order by id", Integer.class);
    }

    private int line(String source, String snippet) {
        return source.substring(0, source.indexOf(snippet)).split("\\R", -1).length;
    }

    @Test
    public void skipsAChangingBindingOnLaterRowsAndReusesThePreviousAmount() throws IOException {
        rows.repeatedAmount();
        assertThat(totals()).containsExactly(160, 160);
        jdbc.execute("delete from receipt");
        rows.repeatedOffset();
        assertThat(totals()).containsExactly(30, 45, 45);
        jdbc.execute("delete from receipt");
        rows.sharedFixedAmount();
        assertThat(totals()).containsExactly(30, 30);
        jdbc.execute("delete from receipt");
        assertThatThrownBy(rows::incompleteFirst).isInstanceOf(DataAccessException.class);
        jdbc.execute("delete from receipt");
        assertThatThrownBy(rows::clearBeforeLaterRow).isInstanceOf(DataAccessException.class);

        String source = Files.readString(FILE);
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), source))
                .filteredOn(issue -> issue.line() >= line(source, "public void repeatedAmount()"))
                .extracting(Violation::message).satisfiesExactly(
                        second -> assertThat(second).contains("?2", "строке 2", "предыдущ"),
                        first -> assertThat(first).contains("?2", "строке 1").doesNotContain("предыдущ"),
                        third -> assertThat(third).contains("?2", "строке 3", "предыдущ"),
                        cleared -> assertThat(cleared).contains("?2", "строке 2", "clearParameters")
                                .doesNotContain("предыдущ"));
    }

    @Test
    public void preservesConstantValuesAndStopsOnUnknownInputsOrSideEffects() {
        String source = """
                import java.util.*;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Client {
                    public void insert(JdbcTemplate jdbc, boolean enabled, List<Integer> input) {
                        String sql = "insert into t values(?, ?)";
                        jdbc.batchUpdate(sql, List.of(1, 3), 9, (s, n) -> {
                            s.setInt(1, n);
                            if (n == 1) { s.setInt(2, n % 2); }
                        });
                        jdbc.batchUpdate(sql, List.of(1, 2), 9, (s, n) -> {
                            s.setInt(1, n);
                            if (enabled) { s.setInt(2, n * 10); }
                        });
                        jdbc.batchUpdate(sql, List.of(1, 2), 9, (s, n) -> {
                            s.setInt(1, n);
                            n = 1;
                            if (n == 1) { s.setInt(2, n); }
                        });
                        jdbc.batchUpdate(sql, input, 9, (s, n) -> {
                            s.setInt(1, n);
                            if (n == 1) { s.setInt(2, n * 10); }
                        });
                        jdbc.batchUpdate(sql, List.of(2, 4), 9, (s, n) -> {
                            if (n == 2) { s.setInt(1, n); s.setInt(2, n); return; }
                            s.setInt(1, n); s.setNull(2, java.sql.Types.INTEGER);
                        });
                        jdbc.batchUpdate(sql, List.of(1, 2), 9, (s, n) -> {
                            s.setInt(1, n);
                            if (n == 1) { s.setInt(2, n); } else { external(s, n); }
                        });
                    }
                }
                """;
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), source)).isEmpty();
    }

    @Test
    public void jdbcKeepsAnIntentionallySharedParameterBetweenBatches() throws Exception {
        try (java.sql.Connection connection = database.getConnection();
             java.sql.PreparedStatement ps = connection.prepareStatement("insert into receipt values (?, ?)")) {
            ps.setInt(1, 1);
            ps.setInt(2, 100);
            ps.addBatch();
            ps.setInt(1, 2);
            ps.addBatch();
            ps.executeBatch();
        }
        assertThat(totals()).containsExactly(100, 100);
        String code = """
                import java.sql.*;
                class Client {
                    public void insert(Connection c) throws SQLException {
                        try (PreparedStatement ps = c.prepareStatement("insert into receipt values (?, ?)")) {
                            ps.setInt(1, 1); ps.setInt(2, 100); ps.addBatch();
                            ps.setInt(1, 2); ps.addBatch();
                            ps.executeBatch();
                        }
                    }
                }
                """;
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), code)).isEmpty();
    }
}
