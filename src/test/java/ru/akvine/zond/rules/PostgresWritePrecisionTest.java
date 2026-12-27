package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.PostgresAmbiguousUpdateRule;
import ru.akvine.zond.rules.logical.PostgresConflictTargetRule;
import ru.akvine.zond.rules.logical.PostgresQualifiedSetTargetRule;
import ru.akvine.zond.rules.logical.PostgresRepeatedUpsertRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class PostgresWritePrecisionTest {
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

    private static final String UPSERT = "INSERT INTO shops(id,revenue,shop_key) VALUES (10,500,70) ON CONFLICT ";
    private static final String ACTION = " DO UPDATE SET revenue=excluded.revenue";

    @Test
    public void conflictTargetMustMatchAnEntireUniqueKeyInAnyOrder() {
        PostgresConflictTargetRule rule = new PostgresConflictTargetRule();
        assertThat(project(UPSERT + ACTION).check(rule)).hasSize(1);
        assertThat(project(UPSERT + "(revenue)" + ACTION).check(rule)).hasSize(1);
        assertThat(project(UPSERT + "(shop_key,id)" + ACTION).check(rule)).hasSize(1);
        assertThat(project(UPSERT + "(shop_key)" + ACTION).check(rule)).isEmpty();
        assertThat(project(UPSERT + "ON CONSTRAINT shops_pkey" + ACTION).check(rule)).isEmpty();
        assertThat(project(UPSERT + "(revenue) DO NOTHING").check(rule)).hasSize(1);
        assertThat(project(UPSERT + "DO NOTHING").check(rule)).isEmpty();
        String link = "INSERT INTO links VALUES (1,2,3) ON CONFLICT ";
        assertThat(project(link + "(to_id,from_id) DO NOTHING").check(rule)).isEmpty();
        assertThat(project(link + "(from_id) DO NOTHING").check(rule)).hasSize(1);
        assertThat(project(UPSERT + "(revenue)" + ACTION)
                .write(CONFIG, "spring.datasource.url=jdbc:sqlite:db").check(rule)).isEmpty();
    }

    @Test
    public void checksRepeatedlyBeforeIndexCreationAndAfterItsRemoval() {
        PostgresConflictTargetRule rule = new PostgresConflictTargetRule();
        String sql = UPSERT + "(revenue)" + ACTION;
        String index = "CREATE UNIQUE INDEX uq_revenue ON shops(revenue) INCLUDE (address);";
        String drop = "DROP INDEX uq_revenue;";
        assertThat(project(sql).check(rule)).hasSize(1);
        assertThat(project(sql).write(V2, index).check(rule)).isEmpty();
        assertThat(project(sql).write(V2, index + drop).check(rule)).hasSize(1);
        String script = sql + ";\n" + index + "\n" + sql + ";\n" + drop + "\n" + sql + ";\n";
        ProjectFixture fixture = new ProjectFixture(folder).write(CONFIG, POSTGRES).write(V1, DDL).write(V2, script);
        assertThat(fixture.lines(rule)).containsExactly("V2__tables.sql:1", "V2__tables.sql:5");
    }

    @Test
    public void expressionPartialAndCoveringIndexesAreNotEquivalentToRawKeys() {
        PostgresConflictTargetRule rule = new PostgresConflictTargetRule();
        String sql = UPSERT + "(address)" + ACTION;
        String key = "CREATE UNIQUE INDEX uq_address ON shops";
        assertThat(project(sql).write(V2, key + "(address) WHERE address IS NOT NULL;").check(rule)).hasSize(1);
        assertThat(project(sql).write(V2, key + "(lower(address));").check(rule)).hasSize(1);
        assertThat(project(sql).write(V2, key + "(address) INCLUDE (revenue);").check(rule)).isEmpty();
        assertThat(project(UPSERT + "(address,revenue) DO NOTHING").write(V2, key + "(address) INCLUDE (revenue);")
                .check(rule)).hasSize(1);
        assertThat(project(UPSERT + "(address) WHERE address IS NOT NULL" + ACTION)
                .write(V2, key + "(address) WHERE address IS NOT NULL;").check(rule)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"(1,2,4),(1,2,5)", "(1,2,4),(3,7,5),(1,02,7)", "(-1,2,4),(-1,2,5)"})
    public void comparesOnlyArbiterColumnsAndHandlesRepeatedValues(String rows) {
        PostgresRepeatedUpsertRule rule = new PostgresRepeatedUpsertRule();
        String insert = "INSERT INTO links(to_id,from_id,kind) VALUES " + rows + " ON CONFLICT (from_id,to_id)";
        assertThat(project(insert + " DO UPDATE SET kind=excluded.kind").check(rule)).hasSize(1);
        assertThat(project(insert + " DO NOTHING").check(rule)).isEmpty();
    }

    @Test
    public void neverAssumesDifferentParametersHaveEqualValuesOrLeaksLiterals() {
        PostgresRepeatedUpsertRule rule = new PostgresRepeatedUpsertRule();
        String insert = "INSERT INTO shops(id,address,revenue,shop_key) VALUES (1,%s,10,5),(2,%s,20,6)"
                + " ON CONFLICT(address)" + ACTION;
        String index = "CREATE UNIQUE INDEX uq ON shops(address);";
        assertThat(project(insert.formatted("?", "?")).write(V2, index).check(rule)).isEmpty();
        assertThat(project(insert.formatted("NULL", "NULL")).write(V2, index).check(rule)).isEmpty();
        assertThat(project(insert.formatted("'a,b'", "'a,c'")).write(V2, index).check(rule)).isEmpty();
        assertThat(project(insert.formatted("'sample-A'", "'sample-A'")).write(V2, index).check(rule))
                .singleElement().satisfies(issue -> assertThat(issue.message()).doesNotContain("sample-A"));
    }

    @Test
    public void updateFromNeedsAValueDependingOnAManySide() {
        PostgresAmbiguousUpdateRule rule = new PostgresAmbiguousUpdateRule();
        String sql = "UPDATE shops s SET revenue=r.total FROM receipts r WHERE s.id=r.shop_id";
        assertThat(project(sql).check(rule)).hasSize(1);
        assertThat(project(sql.replace("r.total", "s.revenue+1")).check(rule)).isEmpty();
        assertThat(project(sql.replace("r.total", "1")).check(rule)).isEmpty();
        assertThat(project(sql + " AND r.id=10").check(rule)).isEmpty();
        assertThat(project(sql).write(V2, "CREATE UNIQUE INDEX uq_shop ON receipts(shop_id);")
                .check(rule)).isEmpty();
    }

    @Test
    public void checksOnlyLeftSideOfAssignmentOnPostgres() {
        PostgresQualifiedSetTargetRule rule = new PostgresQualifiedSetTargetRule();
        String sql = "UPDATE shops s SET s.revenue=s.revenue+10 WHERE s.id=1";
        assertThat(project(sql).check(rule)).hasSize(1);
        assertThat(project(sql.replace("s.revenue=", "revenue=")).check(rule)).isEmpty();
        assertThat(project(UPSERT + "(id) DO UPDATE SET shops.revenue=excluded.revenue").check(rule)).hasSize(1);
        assertThat(project(UPSERT + "(id)" + ACTION).check(rule)).isEmpty();
        assertThat(project(sql).write(CONFIG, "spring.datasource.url=jdbc:mysql://localhost/app").check(rule))
                .isEmpty();
    }

    @Test
    public void rollbackRestoresColumnsKeysAndDroppedTablesForSqlAndDao() {
        PostgresConflictTargetRule rule = new PostgresConflictTargetRule();
        String insert = UPSERT + "(revenue)" + ACTION;
        String changes = """
                BEGIN;
                CREATE UNIQUE INDEX uq ON shops(revenue);
                %s;
                ALTER TABLE shops RENAME COLUMN shop_key TO new_key;
                DROP TABLE shops CASCADE;
                ROLLBACK;
                %s;
                """.formatted(insert, insert);
        ProjectFixture fixture = project(insert).write(V2, changes);
        assertThat(fixture.lines(rule)).containsExactly("Report.java:6", "V2__tables.sql:7");
        String primary = UPSERT + "(shop_key)" + ACTION;
        String rename = "BEGIN; ALTER TABLE shops RENAME COLUMN shop_key TO new_key; ROLLBACK;";
        assertThat(project(primary).write(V2, rename).check(rule)).isEmpty();
    }

    @Test
    public void rollbackToSavepointRetainsEarlierChangesAndCanBeRepeated() {
        String insert = UPSERT + "(revenue)" + ACTION;
        String changes = """
                START TRANSACTION;
                CREATE UNIQUE INDEX uq ON shops(revenue);
                SAVEPOINT ready;
                DROP INDEX uq;
                %s;
                ROLLBACK TO ready;
                %s;
                SAVEPOINT ready;
                DROP INDEX uq;
                RELEASE SAVEPOINT ready;
                %s;
                ROLLBACK TO SAVEPOINT ready;
                %s;
                COMMIT;
                """.formatted(insert, insert, insert, insert);
        ProjectFixture fixture = project(insert).write(V2, changes);
        assertThat(fixture.lines(new PostgresConflictTargetRule()))
                .containsExactly("V2__tables.sql:11", "V2__tables.sql:5");
    }

    @Test
    public void rollbackDoesNotRemoveCommittedUniqueIndex() {
        String create = "CREATE UNIQUE INDEX uq ON shops(revenue);";
        String insert = UPSERT + "(revenue)" + ACTION;
        PostgresConflictTargetRule rule = new PostgresConflictTargetRule();
        assertThat(project(insert).write(V2, "BEGIN;" + create + " COMMIT AND CHAIN; DROP INDEX uq; ROLLBACK;")
                .check(rule)).isEmpty();
        assertThat(project(insert).write(V2, "BEGIN;" + create + " ABORT;").check(rule)).hasSize(1);
        assertThat(project(insert).write(V2, "BEGIN;" + create + " COMMIT;").check(rule)).isEmpty();
    }
}
