package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.DuplicateSetterCallRule;
import ru.akvine.zond.rules.logical.InvalidStatementLimitRule;
import ru.akvine.zond.rules.logical.JdbcAutoCommitBoundaryRule;
import ru.akvine.zond.rules.logical.PreparedStatementSqlOverloadRule;
import ru.akvine.zond.rules.logical.QueryExecutionModeRule;
import ru.akvine.zond.rules.logical.ResultSetColumnIndexRule;

import static org.assertj.core.api.Assertions.assertThat;

public class JdbcStatementContractPrecisionTest {
    private static final String DAO = """
            import java.sql.*;

            class Store {
                public void run(Connection connection, Connection secondary) throws SQLException {
                    %s
                }
            }
            """;
    private static final String PARAMETERIZED = "PreparedStatement prepared = connection.prepareStatement(\"select id from sales\");";
    private static final String PLAIN = "Statement plain = connection.createStatement();";
    private final PreparedStatementSqlOverloadRule overload = new PreparedStatementSqlOverloadRule();
    private final JdbcAutoCommitBoundaryRule commit = new JdbcAutoCommitBoundaryRule();
    private final InvalidStatementLimitRule limit = new InvalidStatementLimitRule();

    @ParameterizedTest
    @ValueSource(strings = {"executeQuery", "execute", "executeUpdate", "executeLargeUpdate", "addBatch"})
    public void aNewSqlStringIsOnlyAllowedOnAPlainStatement(String method) {
        String call = "." + method + "(\"select 1\");";
        String code = DAO.formatted(PARAMETERIZED + "Statement parent = prepared; parent" + call);
        assertThat(RuleTests.lines(overload, code)).hasSize(1);
        assertThat(RuleTests.lines(overload, DAO.formatted(PARAMETERIZED + "prepared." + method + "();"))).isEmpty();
        assertThat(RuleTests.lines(overload, DAO.formatted(PLAIN + "plain" + call))).isEmpty();
        assertThat(RuleTests.lines(overload, DAO.formatted("connection.prepareStatement(\"select 1\")" + call))).hasSize(1);
        assertThat(RuleTests.lines(overload, code.replace("java.sql.*", "example.PreparedStatement"))).isEmpty();
    }

    @Test
    public void callableAndGeneratedKeysOverloadsRetainTheContract() {
        String call = DAO.formatted("CallableStatement proc = connection.prepareCall(\"{call p()}\");"
                + "proc.execute(\"update orders set count=0\", Statement.NO_GENERATED_KEYS);");
        assertThat(RuleTests.lines(overload, call)).hasSize(1);
        String keys = DAO.formatted("PreparedStatement write = connection.prepareStatement("
                + "\"insert into items(id) values (1)\", Statement.RETURN_GENERATED_KEYS); write.executeUpdate();");
        assertThat(RuleTests.lines(overload, keys)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"commit()", "rollback()", "setSavepoint()", "setSavepoint(\"progress\")"})
    public void autoCommitUsesTheLastModeOnTheSameConnection(String operation) {
        String call = "connection." + operation + ";";
        String on = "Connection alias = connection; alias.setAutoCommit(true);";
        String off = "connection.setAutoCommit(false);";
        assertThat(RuleTests.lines(commit, DAO.formatted(on + call))).hasSize(1);
        assertThat(RuleTests.lines(commit, DAO.formatted(off + on + call))).hasSize(1);
        assertThat(RuleTests.lines(commit, DAO.formatted(on + off + call))).isEmpty();
        assertThat(RuleTests.lines(commit, DAO.formatted(on + "secondary.setAutoCommit(false);" + call))).hasSize(1);
        assertThat(RuleTests.lines(commit, DAO.formatted(on + "configure(connection);" + call))).isEmpty();
        assertThat(RuleTests.lines(commit, DAO.formatted("if (secondary.isClosed()) { " + on + " }" + call))).isEmpty();
        assertThat(RuleTests.lines(commit, DAO.formatted(call))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"setFetchSize", "setQueryTimeout", "setMaxRows", "setLargeMaxRows", "setMaxFieldSize"})
    public void negativeLimitsAreDistinctFromZeroAndFromSpringDefaults(String method) {
        String source = DAO.formatted(PLAIN + "final int count = 1 - 4; plain." + method + "(count);");
        assertThat(RuleTests.lines(limit, source)).hasSize(1);
        assertThat(RuleTests.lines(limit, source.replace("1 - 4", "0"))).isEmpty();
        assertThat(RuleTests.lines(limit, source.replace("1 - 4", "200"))).isEmpty();
        assertThat(RuleTests.lines(limit, source.replace(PLAIN, "JdbcTemplate plain = new JdbcTemplate();"))).isEmpty();
    }

    @Test
    public void streamingSentinelAndModeSwitchesAreNotOrdinaryLimitsOrSetters() {
        String mysql = DAO.formatted(PLAIN + "plain.setFetchSize(Integer.MIN_VALUE);");
        assertThat(RuleTests.lines(limit, mysql)).isEmpty();
        String flip = DAO.formatted("connection.setAutoCommit(true); connection.setAutoCommit(false);");
        DuplicateSetterCallRule setters = new DuplicateSetterCallRule();
        assertThat(RuleTests.lines(setters, flip)).isEmpty();
        assertThat(RuleTests.lines(setters, flip.replace("false", "true"))).hasSize(1);
        assertThat(RuleTests.lines(setters, flip.replace("Connection connection", "Preferences connection"))).hasSize(1);
    }

    @Test
    public void aCustomStatementDoesNotCarryJavaSqlProjectionOrExecutionRules() {
        String query = DAO.formatted(PLAIN + "plain.executeUpdate(\"select 1\");"
                + "ResultSet r=plain.executeQuery(\"select id from orders\"); if (r.next()) { r.getInt(2); }");
        QueryExecutionModeRule mode = new QueryExecutionModeRule();
        ResultSetColumnIndexRule columns = new ResultSetColumnIndexRule();
        assertThat(RuleTests.lines(mode, query)).hasSize(1);
        assertThat(RuleTests.lines(columns, query)).hasSize(1);
        String custom = query.replace("java.sql.*", "example.Statement");
        assertThat(RuleTests.lines(mode, custom)).isEmpty();
        assertThat(RuleTests.lines(columns, custom)).isEmpty();
    }

    @Test
    public void anInheritedOverloadOnADecoratorIsCheckedAtItsUseSite() {
        String model = """
                import java.sql.*;
                abstract class TracedQuery implements PreparedStatement {
                    private final PreparedStatement delegate;
                    public TracedQuery(PreparedStatement original) { delegate = original; }

                    @Override
                    public boolean execute(String sql, int keys) throws SQLException {
                        long start = System.nanoTime();
                        boolean result = delegate.execute(sql, keys);
                        trace(System.nanoTime() - start);
                        return result;
                    }
                    public abstract void trace(long duration);
                }
                """;
        assertThat(RuleTests.lines(overload, model)).isEmpty();
        String use = """
                class Caller {
                    public void run(TracedQuery wrapped) throws SQLException {
                        wrapped.execute("select 1", Statement.NO_GENERATED_KEYS);
                    }
                }
                """;
        assertThat(RuleTests.lines(overload, model + use)).containsExactly(17);
        assertThat(RuleTests.lines(overload, model.replace("execute(sql, keys)", "execute(sql, 1)"))).hasSize(1);
        assertThat(RuleTests.lines(overload, model.replace("execute(sql, keys)", "execute(sql.trim(), keys)"))).hasSize(1);
        assertThat(RuleTests.lines(overload, model.replace("implements PreparedStatement", ""))).hasSize(1);
    }
}
