package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.ResultSetWasNullMismatchRule;
import ru.akvine.zond.rules.logical.ResultSetWithoutCurrentRowRule;
import ru.akvine.zond.rules.logical.SpringRowMapperMovesCursorRule;
import ru.akvine.zond.rules.resource.ResultSetClosedByOwnerRule;

import static org.assertj.core.api.Assertions.assertThat;

public class JdbcCursorPrecisionTest {
    private static final String QUERY = """
            import java.sql.*;

            class Prices {
                public int read(Connection connection) throws SQLException {
                    Statement sql = connection.createStatement();
                    ResultSet rows = sql.executeQuery("select id, amount from prices");
                    ResultSet alias = rows;
                    %s
                }
            }
            """;
    private static final String NEXT = "if (!rows.next()) { return 0; } ";
    private static final String GET = "return alias.getInt(1);";

    private final ResultSetWithoutCurrentRowRule position = new ResultSetWithoutCurrentRowRule();
    private final ResultSetClosedByOwnerRule closed = new ResultSetClosedByOwnerRule();
    private final ResultSetWasNullMismatchRule indicator = new ResultSetWasNullMismatchRule();

    @ParameterizedTest
    @ValueSource(strings = {"", "rows.beforeFirst();", "alias.afterLast();", "alias.absolute(0);",
            "if (rows.next()) { return 0; }", "while (alias.next()) { rows.getInt(2); }"})
    public void noCurrentRowWhenTheCursorIsBeforeOrAfterTheResult(String prefix) {
        String source = QUERY.formatted(prefix + GET);
        assertThat(RuleTests.lines(position, source)).hasSize(1);
        assertThat(RuleTests.lines(position, source.replace("return alias.getInt(1);",
                "return alias.next() ? alias.getInt(1) : 0;"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"if (!rows.next()) { return alias.getInt(1); } return 0;",
            "boolean more = alias.next(); if (more) { return 0; } return rows.getInt(1);",
            "return rows.next() ? 0 : rows.getInt(1);",
            "return sql.executeQuery(\"select id from prices\").getInt(1);"})
    public void aFailedMovementHasNoRowEvenWithANegationOrLocalFlag(String body) {
        assertThat(RuleTests.lines(position, QUERY.formatted(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"return rows.getMetaData().getColumnCount();", "return rows.findColumn(\"id\");",
            "while (rows.next()) { if (rows.getInt(2) > 0) { break; } } return alias.getInt(1);",
            "boolean more = rows.next(); return more ? rows.getInt(2) : 0;",
            "if (!alias.next()) { throw new SQLException(); } return rows.getInt(1);",
            "if (advance(rows)) { return rows.getInt(1); } return 0;"})
    public void metadataEscapesAndConditionalBreakAreNotProofOfAnInvalidPosition(String body) {
        assertThat(RuleTests.lines(position, QUERY.formatted(body))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql.close();", "connection.close();", "sql.execute(\"select 1\");",
            "Statement same = sql; same.executeQuery(\"select 1\");",
            "sql.executeUpdate(\"delete from prices where amount = 0\");",
            "sql.getMoreResults();", "sql.getMoreResults(Statement.CLOSE_CURRENT_RESULT);"})
    public void reusingTheOwnerInvalidatesThePreviousResult(String event) {
        assertThat(RuleTests.lines(closed, QUERY.formatted(NEXT + event + GET))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql.getMoreResults(Statement.KEEP_CURRENT_RESULT);",
            "rows.close();", "Statement other = connection.createStatement(); other.close();",
            "Statement other = connection.createStatement(); other.executeQuery(\"select 1\");",
            "if (rows.getInt(1) == 1) { sql.close(); return 0; }"})
    public void otherStatementsAndTheDirectResourceRuleAreSeparate(String event) {
        assertThat(RuleTests.lines(closed, QUERY.formatted(NEXT + event + GET))).isEmpty();
    }

    @Test
    public void reassignmentAndImplicitTryClosureUseTheOriginalOwner() {
        String old = QUERY.formatted(NEXT + "rows = sql.executeQuery(\"select 3\"); " + NEXT + GET);
        assertThat(RuleTests.lines(closed, old)).hasSize(1);
        assertThat(RuleTests.lines(closed, old.replace("return alias.getInt", "return rows.getInt"))).isEmpty();
        String implicit = """
                import java.sql.*;
                class Service {
                    public long first(Connection c) throws SQLException {
                        ResultSet r;
                        try (Statement s = c.createStatement()) {
                            r = s.executeQuery("select id from prices");
                            r.next();
                        }
                        return r.getLong(1);
                    }
                }
                """;
        assertThat(RuleTests.lines(closed, implicit)).hasSize(1);
    }

    @Test
    public void wasNullMustReferToTheLastColumnOfThisRow() {
        String prefix = NEXT + "int amount = rows.getInt(2); ";
        String suffix = "return rows.wasNull() ? 100 : amount;";
        assertThat(RuleTests.lines(indicator, QUERY.formatted(prefix + "int id = alias.getInt(1); " + suffix))).hasSize(1);
        assertThat(RuleTests.lines(indicator, QUERY.formatted(prefix + "rows.getInt(2); " + suffix))).isEmpty();
        assertThat(RuleTests.lines(indicator, QUERY.formatted(prefix + "rows.getMetaData(); " + suffix))).isEmpty();
        assertThat(RuleTests.lines(indicator, QUERY.formatted(prefix + "int id = rows.getInt(1); "
                + "return rows.wasNull() ? amount : id;"))).isEmpty();
        assertThat(RuleTests.lines(indicator, QUERY.formatted(NEXT + "return rows.wasNull() ? 0 : 1;"))).hasSize(1);
        assertThat(RuleTests.lines(indicator, QUERY.formatted(prefix + "boolean absent = rows.wasNull(); "
                + "rows.getInt(1); return absent ? 0 : amount;"))).isEmpty();
    }

    @Test
    public void nestedStatementsAndNonJdbcClassesCannotInvalidateTheJdbcCursor() {
        String sql = QUERY.formatted(NEXT + "Runnable later = () -> { try { sql.close(); } catch (SQLException e) { "
                + "throw new IllegalStateException(e); } }; " + GET);
        assertThat(RuleTests.lines(closed, sql)).isEmpty();
        String custom = QUERY.formatted("sql.close(); " + GET).replace("java.sql.*", "example.database.*");
        assertThat(RuleTests.lines(position, custom)).isEmpty();
        assertThat(RuleTests.lines(closed, custom)).isEmpty();
    }

    @Test
    public void springMovesTheCursorForRowCallbacksButHandsTheWholeResultToExtractors() {
        String mapper = """
                import java.sql.*;
                import org.springframework.jdbc.core.*;
                class Prices {
                    private JdbcTemplate jdbc;
                    public void read() {
                        String sql = "select id from prices";
                        jdbc.query(sql, (rs, row) -> { rs.next(); return rs.getInt(1); });
                        jdbc.query(sql, rs -> { int total = 0; while (rs.next()) { total += rs.getInt(1); } return total; });
                        RowCallbackHandler callback = rs -> { rs.next(); };
                        jdbc.query(sql, callback);
                    }
                }
                """;
        SpringRowMapperMovesCursorRule rule = new SpringRowMapperMovesCursorRule();
        assertThat(RuleTests.lines(rule, mapper)).containsExactlyInAnyOrder(7, 9);
        assertThat(RuleTests.lines(rule, mapper.replace("org.springframework.jdbc.core.*",
                "example.JdbcTemplate"))).isEmpty();
        String reference = """
                import java.sql.*;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Reader {
                    public static int read(ResultSet rs, int index) throws SQLException {
                        ResultSet copy = rs;
                        copy.next();
                        return rs.getInt(1);
                    }
                    public void on(JdbcTemplate jdbc) { jdbc.query("select id from prices", Reader::read); }
                }
                """;
        assertThat(RuleTests.lines(rule, reference)).hasSize(1);
    }

    @Test
    public void anIndexAndAColumnNameCanBeTwoReferencesToTheSameColumn() {
        String example = QUERY.formatted(NEXT + "int n = rows.getInt(2); alias.getString(\"id\"); "
                + "return rows.wasNull() ? 9 : n;");
        assertThat(RuleTests.lines(indicator, example)).hasSize(1);
        assertThat(RuleTests.lines(indicator, example.replace("getString(\"id\")", "getString(\"AMOUNT\")"))).isEmpty();
        assertThat(RuleTests.lines(indicator, example.replace("select id, amount", "select *"))).isEmpty();
        assertThat(RuleTests.lines(indicator, example.replace("select id, amount", "select code as id, amount"))).hasSize(1);
    }
}
