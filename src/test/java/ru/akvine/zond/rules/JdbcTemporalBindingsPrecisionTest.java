package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DaoQueryParameterMismatchRule;
import ru.akvine.zond.rules.logical.EmptyJdbcBatchRule;
import ru.akvine.zond.rules.performance.UntypedBatchParametersRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class JdbcTemporalBindingsPrecisionTest {
    private static final String DAO = """
            import java.sql.*;
            import java.util.*;
            import org.springframework.jdbc.core.*;
            import org.springframework.jdbc.core.namedparam.*;
            class InvoiceDao {
                JdbcTemplate jdbc;
                NamedParameterJdbcTemplate named;
                static final String SQL = "insert into receipt (id, total) values (?,?)";
                public void write(Connection conn, boolean partial) throws SQLException {
                    %s
                }
            }
            """;

    @Test
    public void capturesTheRowReferenceAtEachAdd() {
        String draft = """
                List<Object[]> rows = new LinkedList<>();
                Object[] values = new Object[]{10, 40};
                rows.add(values);
                values = new Object[]{11};
                rows.add(values);
                jdbc.batchUpdate(SQL, rows);
                """;
        DaoQueryParameterMismatchRule rule = new DaoQueryParameterMismatchRule();
        assertThat(RuleTests.check(rule, DAO.formatted(draft))).hasSize(1);
        assertThat(RuleTests.check(rule, DAO.formatted(draft.replace("{11}", "{11, 42}")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(draft.replace("values = new Object[]{11};",
                "if (partial) { values = new Object[]{11}; }")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(draft.replace("values = new Object[]{11};",
                "values[0] = 11;")))).isEmpty();
    }

    @Test
    public void comparesExpandedJdbcSlotsForKnownSetsAndCopies() {
        String batch = """
                named.batchUpdate("delete from receipt where id in (:ids)", new Map[]{
                    Map.of("ids", Set.of(1,2)), Map.of("ids", Set.of(3))
                });
                """;
        DaoQueryParameterMismatchRule rule = new DaoQueryParameterMismatchRule();
        assertThat(RuleTests.check(rule, DAO.formatted(batch))).hasSize(1);
        assertThat(RuleTests.check(rule, DAO.formatted(batch.replace("Set.of(3)", "Set.of(3,4)")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(batch.replace("Set.of(3)", "Collections.singleton(3)"))))
                .hasSize(1);
        assertThat(RuleTests.check(rule, DAO.formatted(batch.replace("Set.of(3)", "dynamicIds()")))).isEmpty();
    }

    @Test
    public void modelsCopyConstructionAndIgnoresUnknownContents() {
        EmptyJdbcBatchRule rule = new EmptyJdbcBatchRule();
        String empty = "List<Object[]> input = Collections.emptyList(); jdbc.batchUpdate(SQL, List.copyOf(input));";
        assertThat(RuleTests.check(rule, DAO.formatted(empty))).hasSize(1);
        assertThat(RuleTests.check(rule, DAO.formatted(empty.replace("Collections.emptyList()", "records()"))))
                .isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(empty.replace("List.copyOf", "Factory.copyOf")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted("""
                List<Object[]> input = new ArrayList<>();
                input.add(new Object[]{10,30});
                jdbc.batchUpdate(SQL, List.copyOf(input));
                """))).isEmpty();
    }

    @Test
    public void distinguishesCounterEffectsAndUnknownControlFlow() {
        DaoQueryParameterMismatchRule rule = new DaoQueryParameterMismatchRule();
        String job = """
                jdbc.batchUpdate(SQL, List.of(1, 2), 8, (ps, id) -> {
                    int column = 1;
                    ps.setInt(column++, id);
                    ps.setInt(column + 1, id * 10);
                });
                """;
        assertThat(RuleTests.check(rule, DAO.formatted(job))).hasSize(1);
        assertThat(RuleTests.check(rule, DAO.formatted(job.replace("column + 1", "column++")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(job.replace("column + 1", "column")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(job.replace("int column = 1;", "int column = partial ? 1 : 0;"))))
                .isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(job.replace("ps.setInt(column + 1",
                "if (partial) { column--; } ps.setInt(column + 1")))).isEmpty();
    }

    @Test
    public void followsLocalAliasOfTheSamePreparedStatement() {
        String batch = """
                try (PreparedStatement ps = conn.prepareStatement(SQL)) {
                    ps.setInt(1, 1);
                    ps.setInt(2, 20);
                    ps.addBatch();
                    PreparedStatement other = ps;
                    other.clearParameters();
                    other.setInt(1, 2);
                    other.addBatch();
                    other.executeBatch();
                }
                """;
        DaoQueryParameterMismatchRule rule = new DaoQueryParameterMismatchRule();
        assertThat(RuleTests.check(rule, DAO.formatted(batch))).hasSize(1);
        assertThat(RuleTests.check(rule, DAO.formatted(batch.replace("other.clearParameters();", "")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(batch.replace("other.addBatch();",
                "bindRest(other); other.addBatch();")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(batch.replace("other.clearParameters();",
                "other = conn.prepareStatement(\"delete from receipt where id = ?\");")))).isEmpty();
    }

    @Test
    public void separatesReassignmentFromAnActualWriteToABatchRow(@TempDir Path root) {
        String operation = """
                List<Object[]> rows = new ArrayList<>();
                Object[] values = new Object[]{10, 40};
                rows.add(values);
                values = new Object[]{11, 42};
                rows.add(values);
                jdbc.batchUpdate(SQL, List.copyOf(rows));
                """;
        assertThat(metadata(root, operation)).isEmpty();
        assertThat(metadata(root, operation.replace("10, 40", "10, null"))).hasSize(1);
        assertThat(metadata(root, operation.replace("11, 42", "11, null"))).hasSize(1);
        assertThat(metadata(root, operation.replace("jdbc.batchUpdate",
                "values[1] = null; jdbc.batchUpdate"))).hasSize(1);
        assertThat(metadata(root, operation.replace("values = new Object[]{11",
                "change(values); values = new Object[]{11"))).hasSize(1);
    }

    @Test
    public void checksTheElementsExpandedByNamedJdbcParameters(@TempDir Path root) {
        String operation = """
                named.batchUpdate("delete from receipt where id in (:ids)", new Map[]{
                    Map.of("ids", Set.copyOf(List.of(1,2))), Map.of("ids", Collections.unmodifiableSet(Set.of(3,4)))
                });
                """;
        assertThat(metadata(root, operation)).isEmpty();
        assertThat(metadata(root, operation.replace("Set.copyOf(List.of(1,2))",
                "Collections.unmodifiableList(Arrays.asList(1, null))"))).hasSize(1);
        assertThat(metadata(root, operation.replace("Set.copyOf(List.of(1,2))",
                "Collections.singleton(new Object[]{1, null})"))).hasSize(1);
    }

    private List<Violation> metadata(Path root, String body) {
        return new ProjectFixture(root).source("InvoiceDao.java", DAO.formatted(body))
                .check(new UntypedBatchParametersRule());
    }
}
