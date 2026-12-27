package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.PostgresConcurrentIndexTransactionRule;
import ru.akvine.zond.rules.logical.PostgresInvalidRowLockRule;
import ru.akvine.zond.rules.logical.RecursiveQueryCycleRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class PostgresLockPrecisionTest {
    private static final String CONFIG = "src/main/resources/application.properties";
    private static final String POSTGRES = "spring.datasource.url=jdbc:postgresql://localhost/app";
    private static final String V1 = "src/main/resources/db/migration/V1__schema.sql";
    private static final String V2 = "src/main/resources/db/migration/V2__tables.sql";
    private static final String DDL = """
            CREATE TABLE shops (
                id int PRIMARY KEY,
                revenue int NOT NULL,
                address text,
                shop_key int NOT NULL UNIQUE
            );
            CREATE TABLE receipts (
                id int PRIMARY KEY,
                shop_id int REFERENCES shops(id),
                total int NOT NULL,
                year_no int NOT NULL
            );
            CREATE TABLE links (
                from_id int,
                to_id int,
                kind int NOT NULL,
                CONSTRAINT pk_links PRIMARY KEY (from_id, to_id)
            );
            """;
    private static final String DAO = """
            import java.sql.*;

            class Report {
                public boolean read(Connection connection) throws SQLException {
                    String statement = "%s";
                    try (PreparedStatement query = connection.prepareStatement(statement);
                         ResultSet rows = query.executeQuery()) {
                        return rows.next();
                    }
                }
            }
            """;

    @TempDir
    public Path folder;

    private ProjectFixture project(String sql) {
        return new ProjectFixture(folder)
                .write(V1, DDL)
                .write(CONFIG, POSTGRES)
                .source("src/main/java/Report.java", DAO.formatted(sql.replace("\"", "\\\"")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"FOR UPDATE", "FOR SHARE", "FOR KEY SHARE", "FOR NO KEY UPDATE",
            "FOR UPDATE SKIP LOCKED", "FOR KEY SHARE NOWAIT"})
    public void locksOnlyRowsDirectlyAvailableAtThisQueryLevel(String lock) {
        PostgresInvalidRowLockRule rule = new PostgresInvalidRowLockRule();
        assertThat(project("SELECT DISTINCT shop_id FROM receipts " + lock).check(rule)).hasSize(1);
        assertThat(project("SELECT shop_id FROM receipts GROUP BY shop_id " + lock).check(rule)).hasSize(1);
        assertThat(project("SELECT MIN(id) FROM shops " + lock).check(rule)).hasSize(1);
        assertThat(project("SELECT row_number() over(order by id) FROM shops " + lock).check(rule)).hasSize(1);
        assertThat(project("SELECT id FROM shops UNION ALL SELECT shop_id FROM receipts " + lock)
                .check(rule)).hasSize(1);
        assertThat(project("SELECT max(id) FROM (SELECT id FROM shops " + lock + ") t").check(rule)).isEmpty();
        assertThat(project("SELECT id FROM shops ORDER BY id LIMIT 2 " + lock).check(rule)).isEmpty();
    }

    @Test
    public void accountsForNullableJoinSideAndOfClause() {
        PostgresInvalidRowLockRule rule = new PostgresInvalidRowLockRule();
        String root = "SELECT s.id FROM shops s LEFT JOIN receipts r ON s.id=r.shop_id ";
        assertThat(project(root + "FOR UPDATE OF s SKIP LOCKED").check(rule)).isEmpty();
        assertThat(project(root + "FOR UPDATE OF r SKIP LOCKED").check(rule)).hasSize(1);
        assertThat(project(root + "FOR SHARE OF s,r NOWAIT").check(rule)).hasSize(1);
        assertThat(project(root + "FOR UPDATE").check(rule)).hasSize(1);
        assertThat(project(root.replace("LEFT", "INNER") + "FOR UPDATE").check(rule)).isEmpty();
        assertThat(project(root + "FOR UPDATE").write(CONFIG, "spring.datasource.url=jdbc:mysql://localhost/app")
                .check(rule)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE INDEX CONCURRENTLY ix ON shops(address)",
            "CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS ix ON shops(address)",
            "DROP INDEX CONCURRENTLY IF EXISTS ix", "REINDEX INDEX CONCURRENTLY ix"})
    public void tracksTransactionBoundariesAndSavepoints(String command) {
        PostgresConcurrentIndexTransactionRule rule = new PostgresConcurrentIndexTransactionRule();
        String script = """
                START TRANSACTION;
                SAVEPOINT point_a;
                ROLLBACK TO point_a;
                %s;
                COMMIT;
                %s;
                BEGIN;
                %s;
                ROLLBACK;
                %s;
                """.formatted(command, command, command, command);
        ProjectFixture fixture = new ProjectFixture(folder).write(CONFIG, POSTGRES).write(V1, DDL).write(V2, script);
        assertThat(fixture.lines(rule)).containsExactly("V2__tables.sql:4", "V2__tables.sql:8");
    }

    @Test
    public void resolvesDialectAndTransactionModeOfEachChangeSet() {
        String changes = """
                --liquibase formatted sql
                --changeset team:one dbms:postgresql
                CREATE INDEX CONCURRENTLY ix_a ON shops(address);
                --changeset team:two dbms:postgresql runInTransaction:false
                CREATE INDEX CONCURRENTLY ix_b ON shops(address);
                --changeset team:three dbms:!postgresql
                CREATE INDEX CONCURRENTLY ix_c ON shops(address);
                --changeset team:four dbms:postgresql runInTransaction:true
                DROP INDEX CONCURRENTLY ix_a;
                --changeset team:five dbms:sqlite
                SELECT DISTINCT id FROM shops FOR UPDATE;
                --changeset team:six dbms:postgresql
                SELECT DISTINCT id FROM shops FOR UPDATE;
                """;
        ProjectFixture fixture = new ProjectFixture(folder).write(V1, DDL).write(V2, changes);
        assertThat(fixture.lines(new PostgresConcurrentIndexTransactionRule()))
                .containsExactly("V2__tables.sql:3", "V2__tables.sql:9");
        assertThat(fixture.lines(new PostgresInvalidRowLockRule())).containsExactly("V2__tables.sql:13");
    }

    @Test
    public void cycleRequiresActualRecursiveJoinAndNoVisitedNodeGuard() {
        RecursiveQueryCycleRule rule = new RecursiveQueryCycleRule();
        String graph = "CREATE TABLE branch(id int PRIMARY KEY, parent_id int REFERENCES branch(id));";
        String start = "WITH RECURSIVE tree(id,parent_id,depth) AS (SELECT id,parent_id,0 FROM branch"
                + " WHERE id=2 UNION ALL SELECT n.id,n.parent_id,t.depth+1 FROM branch n"
                + " JOIN tree t ON t.id=n.parent_id";
        String tail = ") SELECT id FROM tree";
        assertThat(project(start + tail).write(V1, graph).check(rule)).hasSize(1);
        assertThat(project(start + " WHERE t.depth<15" + tail).write(V1, graph).check(rule)).isEmpty();
        assertThat(project(start + ") CYCLE id SET visited USING route SELECT id FROM tree")
                .write(V1, graph).check(rule)).isEmpty();
        assertThat(project(start + tail).write(V1, graph.replace(" REFERENCES branch(id)", ""))
                .check(rule)).isEmpty();
        assertThat(project("WITH RECURSIVE x(i) AS (VALUES(0) UNION ALL SELECT i+1 FROM x WHERE i<5) SELECT i FROM x")
                .check(rule)).isEmpty();
    }
}
