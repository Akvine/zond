package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.JdbcTransactionWithoutRollbackRule;
import ru.akvine.zond.rules.performance.BatchOutsideTransactionRule;
import ru.akvine.zond.rules.performance.JdbcUrlWithoutBatchRewriteRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class BatchConnectionPrecisionTest {
    @TempDir
    private Path root;

    @Test
    public void aTransactionOnAnotherConnectionMustNotHideTheBatch() {
        assertThat(lines("""
                Connection first = db.getConnection();
                Connection second = db.getConnection();
                first.setAutoCommit(false);
                PreparedStatement one = first.prepareStatement(sql);
                PreparedStatement two = second.prepareStatement(sql);
                for (String id : ids) { one.addBatch(); two.addBatch(); }
                one.executeBatch();
                two.executeBatch();
                """)).containsExactly(8);
    }

    @Test
    public void statementAndConnectionAliasesResolveToTheirDefinitions() {
        assertThat(lines("""
                Connection first = db.getConnection();
                Connection alias = first;
                PreparedStatement statement = first.prepareStatement(sql);
                PreparedStatement writer = statement;
                alias.setAutoCommit(false);
                for (String id : ids) { writer.addBatch(); }
                statement.executeBatch();
                first.commit();
                for (String id : ids) { statement.addBatch(); }
                writer.executeLargeBatch();
                first.rollback();
                for (String id : ids) { writer.addBatch(); }
                writer.executeBatch();
                alias.setAutoCommit(true);
                for (String id : ids) { writer.addBatch(); }
                statement.executeBatch();
                """)).containsExactly(16);
    }

    @Test
    public void onlyOperationsOfTheOwnedStatementMatter() {
        assertThat(lines("""
                Connection owned = db.getConnection();
                Statement local = owned.createStatement();
                for (String id : ids) { external.addBatch(); }
                external.executeBatch();
                local.addBatch(sql);
                local.executeBatch();
                local.addBatch(sql);
                local.addBatch(sql);
                local.clearBatch();
                local.addBatch(sql);
                local.executeLargeBatch();
                local.addBatch(sql);
                local.addBatch(sql);
                local.executeBatch();
                """)).containsExactly(14);
    }

    @Test
    public void reassigningTheConnectionDoesNotMoveTheOldStatementIntoTheNewTransaction() {
        assertThat(lines("""
                Connection c = db.getConnection();
                PreparedStatement write = c.prepareStatement(sql);
                c = db.getConnection();
                c.setAutoCommit(false);
                for (String id : ids) { write.addBatch(); }
                write.executeBatch();
                """)).containsExactly(6);
    }

    @Test
    public void unknownAutoCommitDoesNotBecomeAProvenTransaction() {
        List<Violation> findings = app("""
                Connection c = db.getConnection();
                c.setAutoCommit(flag);
                PreparedStatement write = c.prepareStatement(sql);
                for (String id : ids) { write.addBatch(); }
                write.executeBatch();
                """).check(new BatchOutsideTransactionRule());
        assertThat(findings).singleElement().satisfies(issue ->
                assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION));
    }

    @Test
    public void dataSourceSettingsAndUserDefinedMethodsAreNotManualConnectionTransactions() {
        ProjectFixture app = app("""
                HikariConfig config = new HikariConfig();
                config.setAutoCommit(false);
                Connection c = db.getConnection();
                Writer unrelated = this;
                unrelated.addBatch();
                unrelated.executeBatch();
                unrelated.setAutoCommit(false);
                c.setAutoCommit(false);
                c.commit();
                """);
        assertThat(app.check(new BatchOutsideTransactionRule())).isEmpty();
        assertThat(app.check(new JdbcUrlWithoutBatchRewriteRule())).isEmpty();
        assertThat(new JdbcTransactionWithoutRollbackRule().check(app.context().sources().getFirst()))
                .extracting(issue -> issue.line() - 3).containsExactly(8);
    }

    @Test
    public void mutuallyExclusiveRollbacksAndASecondTransactionDoNotSatisfyTheFirst() {
        ProjectFixture app = app("""
                Connection first = db.getConnection();
                if (flag) { first.setAutoCommit(false); }
                else { first.rollback(); }
                Connection second = db.getConnection();
                second.setAutoCommit(false);
                second.commit();
                second.setAutoCommit(true);
                second.setAutoCommit(false);
                try { write(second); } catch (Exception problem) { second.rollback(); }
                """);
        assertThat(new JdbcTransactionWithoutRollbackRule().check(app.context().sources().getFirst()))
                .extracting(issue -> issue.line() - 3).containsExactly(2, 5);
    }

    private List<Integer> lines(String body) {
        return app(body).check(new BatchOutsideTransactionRule()).stream().map(issue -> issue.line() - 3).toList();
    }

    private ProjectFixture app(String body) {
        String source = """
                class Writer {
                    public void save(DataSource db, PreparedStatement external, List<String> ids,
                                     String sql, boolean flag) throws Exception {
                """ + body + "    }\n}\n";
        return new ProjectFixture(root)
                .write("src/main/resources/application.properties", "spring.datasource.url=jdbc:mysql://db/app\n")
                .source("Writer.java", source);
    }
}
