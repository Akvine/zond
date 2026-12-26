package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import accuracy.HolderTransactionManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.JdbcTransactionWithoutRollbackRule;

public class JdbcRollbackPrecisionTest {
    private String fixture() throws IOException {
        return Files.readString(Path.of("src/test/java/accuracy/HolderTransactionManager.java"));
    }

    private List<Violation> scan(String code) {
        return RuleTests.check(new JdbcTransactionWithoutRollbackRule(), code);
    }

    @Test
    public void springRollsBackOnTheConnectionSelectedInTheOtherCallback() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             Statement statement = connection.createStatement()) {
            statement.execute("create table marker (id int)");
            TransactionTemplate transactions = new TransactionTemplate(new HolderTransactionManager(connection));
            assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
                try {
                    statement.executeUpdate("insert into marker values(5)");
                } catch (SQLException failure) {
                    throw new IllegalStateException(failure);
                }
                throw new IllegalArgumentException("force rollback");
            })).isInstanceOf(IllegalArgumentException.class);
            try (java.sql.ResultSet rows = statement.executeQuery("select count(*) from marker")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isZero();
            }
        }
        assertThat(scan(fixture())).isEmpty();
    }

    @Test
    public void anotherFactoryConnectionOrHolderCannotProveARollback() throws IOException {
        String code = fixture();
        assertThat(scan(code.replace("rollbackWork.getConnectionHolder()", "rollbackWork.getAuditHolder()")))
                .hasSize(1);
        assertThat(scan(code.replace("status.getTransaction()", "other.getTransaction()"))).hasSize(1);
        assertThat(scan(code.replace("getConnectionHolder().getConnection()", "getDataSource().getConnection()")))
                .hasSize(1);
        assertThat(scan(code.replace("active.rollback()", "active.commit()"))).hasSize(1);
        assertThat(scan(code.replace("active.rollback()", "active.rollback(savepoint)"))).hasSize(1);
    }

    @Test
    public void callbackNamesByThemselvesAndDeferredActionsAreInsufficient() throws IOException {
        String code = fixture();
        assertThat(scan(code.replace("org.springframework.transaction.support.AbstractPlatformTransactionManager",
                "example.AbstractPlatformTransactionManager"))).hasSize(1);
        assertThat(scan(code.replace("active.rollback();", "Runnable action = () -> active.rollback();")))
                .hasSize(1);
        assertThat(scan(code.replace("active.rollback();", "if (false) { active.rollback(); }"))).hasSize(1);
        assertThat(scan(code.replace("active.rollback();", "if (debug) { return; } active.rollback();"))).hasSize(1);
        assertThat(scan(code.replace("active.rollback();", "if (debug) { active.rollback(); }"))).hasSize(1);
    }

    @Test
    public void followsDelegationWithTheCorrectParameterAndAliases() {
        String code = """
                import java.sql.Connection;
                class Store {
                    public void update(Connection db, Connection backup) throws Exception {
                        db.setAutoCommit(false);
                        try { save(); db.commit(); }
                        catch (Exception ex) { undo(ex, db); }
                    }
                    private void undo(Exception error, Connection target) throws Exception {
                        Connection alias = target;
                        alias.rollback();
                    }
                }
                """;
        assertThat(scan(code)).isEmpty();
        assertThat(scan(code.replace("undo(ex, db)", "undo(ex, backup)"))).hasSize(1);
        assertThat(scan(code.replace("undo(ex, db)", "other.undo(ex, db)"))).hasSize(1);
        assertThat(scan(code.replace("alias.rollback();", "if (false) { alias.rollback(); }"))).hasSize(1);
        assertThat(scan(code.replace("alias.rollback();", "undo(error, alias);"))).hasSize(1);
    }

    @Test
    public void unreachableEnablingAndRollbackDoNotAffectTheLiveTransaction() {
        assertThat(scan("""
                import java.sql.Connection;
                class Store {
                    public void run(Connection one, Connection two) throws Exception {
                        if (false) { one.setAutoCommit(false); }
                        two.setAutoCommit(false);
                        if (false) { two.rollback(); }
                    }
                }
                """)).extracting(Violation::line).containsExactly(5);
    }
}
