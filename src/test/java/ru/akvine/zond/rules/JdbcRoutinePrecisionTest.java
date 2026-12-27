package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.CallableStatementEarlyReadRule;
import ru.akvine.zond.rules.logical.CallableStatementInOutReuseRule;
import ru.akvine.zond.rules.logical.CallableStatementMissingBindingRule;
import ru.akvine.zond.rules.logical.CallableStatementModeConflictRule;
import ru.akvine.zond.rules.logical.CallableStatementParameterIndexRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class JdbcRoutinePrecisionTest {
    private static final String DAO = """
            import java.sql.*;

            class Totals {
                public int sum(Connection connection) throws SQLException {
                    String sql = "%s";
                    try (CallableStatement call = connection.prepareCall(sql)) {
                        %s
                    }
                }
            }
            """;
    private static final String FUNCTION = "{? = call calculate(?)}";
    private static final String INPUT = "call.setInt(2, 9); ";
    private static final String OUTPUT = "call.registerOutParameter(1, Types.INTEGER); ";
    private static final String READ = "return call.getInt(1);";
    private static final String RUN = "call.execute(); ";
    private static final String NEXT = "{call next_number(?)}";
    private static final String DDL = """
            CREATE OR REPLACE PROCEDURE next_number(INOUT value_number integer)
            LANGUAGE plpgsql AS $$ BEGIN value_number := value_number + 1; END $$;
            """;
    private static final String INITIAL = "call.setInt(1, 7); ";
    private static final String REPEAT = OUTPUT + INITIAL + RUN + RUN + READ;
    private static final String MIGRATION = "src/main/resources/db/migration/V1__routines.sql";

    private final CallableStatementParameterIndexRule index = new CallableStatementParameterIndexRule();
    private final CallableStatementEarlyReadRule read = new CallableStatementEarlyReadRule();
    private final CallableStatementMissingBindingRule missing = new CallableStatementMissingBindingRule();
    private final CallableStatementModeConflictRule direction = new CallableStatementModeConflictRule();
    private final CallableStatementInOutReuseRule reuse = new CallableStatementInOutReuseRule();

    @TempDir
    public Path folder;

    @ParameterizedTest
    @ValueSource(strings = {"call.setInt(0, 7);", "call.registerOutParameter(3, Types.INTEGER);",
            "final int amount = 2; call.setLong(amount + 1, 99L);", "call.getObject(4);",
            "CallableStatement another = call; another.setNull(8, Types.INTEGER);"})
    public void functionReturnValueCountsAsOnePosition(String invalid) {
        String example = DAO.formatted(FUNCTION, OUTPUT + INPUT + RUN + invalid + READ);
        assertThat(RuleTests.lines(index, example)).hasSize(1);
        assertThat(RuleTests.lines(index, example.replace(invalid, ""))).isEmpty();
        assertThat(RuleTests.lines(index, example.replace("java.sql.*", "mock.Connection"))).isEmpty();
    }

    @Test
    public void ignoresQuestionMarksInLiteralsAndCommentsAndNonParameterOptions() {
        String sql = "{? = call calculate('?', ? /* ? */)}";
        String code = DAO.formatted(sql, "call.setFetchSize(20); " + OUTPUT + INPUT + RUN + READ);
        assertThat(RuleTests.lines(index, code)).isEmpty();
        assertThat(RuleTests.lines(missing, code)).isEmpty();
        assertThat(RuleTests.lines(index, code.replace("setInt(2", "setInt(3"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"call.setInt(2, 9);", "call.registerOutParameter(1, Types.INTEGER);",
            "call.registerOutParameter(1, Types.INTEGER); call.setInt(2, 9); call.clearParameters();"})
    public void missingInputOrRegistrationAtExecutionHasOnePrimaryCause(String bind) {
        String code = DAO.formatted(FUNCTION, bind + RUN + READ);
        assertThat(RuleTests.lines(missing, code)).hasSize(1);
        assertThat(RuleTests.lines(index, code)).isEmpty();
        assertThat(RuleTests.lines(read, code)).isEmpty();
    }

    @Test
    public void executionMustBeOnTheSameHandle() {
        String other = "try (CallableStatement second = connection.prepareCall(sql)) { "
                + (OUTPUT + INPUT + RUN).replace("call.", "second.") + " } ";
        String code = DAO.formatted(FUNCTION, INPUT + OUTPUT + other + READ);
        assertThat(RuleTests.lines(read, code)).hasSize(1);
        String alias = DAO.formatted(FUNCTION, INPUT + OUTPUT + "CallableStatement target=call; target.execute(); " + READ);
        assertThat(RuleTests.lines(read, alias)).isEmpty();
    }

    @Test
    public void followsPrivateBindersWithoutAssumingThatExternalMethodsAreEmpty() {
        String extra = "private static void bind(CallableStatement s) throws SQLException { "
                + (INPUT + OUTPUT).replace("call.", "s.") + " }";
        String code = DAO.formatted(FUNCTION, "bind(call); " + RUN + READ)
                .replace("class Totals {", "class Totals { " + extra);
        assertThat(RuleTests.lines(missing, code)).isEmpty();
        assertThat(RuleTests.lines(missing, code.replace("s.setInt(2, 9);", ""))).hasSize(1);
        assertThat(RuleTests.lines(missing, code.replace(extra, ""))).isEmpty();
    }

    @Test
    public void repeatedExecutionNeedsAnExplicitInOutValueForPortableResults() {
        String code = DAO.formatted(NEXT, REPEAT);
        assertThat(RuleTests.lines(reuse, code)).isEmpty();
        assertThat(fixture(code, DDL).check(reuse)).hasSize(1);
        String rebound = DAO.formatted(NEXT, OUTPUT + INITIAL + RUN + INITIAL + RUN + READ);
        assertThat(fixture(rebound, DDL).check(reuse)).isEmpty();
        assertThat(fixture(code, DDL.replace("INOUT", "OUT")).check(reuse)).isEmpty();
    }

    @Test
    public void directionComesFromTheApplicableSignatureAndNotFromTheRoutineNameAlone() {
        String code = DAO.formatted(NEXT, INITIAL + OUTPUT + RUN + READ);
        String input = DDL.replace("INOUT", "IN");
        assertThat(fixture(code, input).check(direction)).hasSize(1);
        assertThat(fixture(code, DDL).check(direction)).isEmpty();
        assertThat(fixture(code, input.replace("next_number", "billing.next_number")).check(direction)).isEmpty();
        assertThat(fixture(code, input + DDL.replace("integer", "bigint")).check(direction)).isEmpty();
        assertThat(fixture(code, input + "DROP PROCEDURE next_number(integer);").check(direction)).isEmpty();
        assertThat(fixture(code, input.replace("integer", "decimal(10, 2)")).check(direction)).hasSize(1);
    }

    @Test
    public void indexCalculationsFollowTheSameConditionAsDynamicSql() {
        String dynamic = """
                import java.sql.*;
                class Apply {
                    public void run(Connection conn, boolean full) throws SQLException {
                        String sql = full ? "{call set_limits(?, ?)}" : "{call set_limits(?)}";
                        try (CallableStatement st = conn.prepareCall(sql)) {
                            st.setInt(1, 42);
                            if (full) { st.setInt(2, 55); }
                            st.execute();
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(index, dynamic)).isEmpty();
        assertThat(RuleTests.lines(missing, dynamic)).isEmpty();
        String reversed = dynamic.replace("if (full)", "if (!full)");
        assertThat(RuleTests.lines(index, reversed)).hasSize(1);
        assertThat(RuleTests.lines(missing, reversed)).hasSize(1);
    }

    private ProjectFixture fixture(String source, String migration) {
        return new ProjectFixture(folder).source("src/main/java/Totals.java", source).write(MIGRATION, migration);
    }
}
