package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.SqlBreakingChangeRule;
import ru.akvine.zond.rules.logical.SqlChangeWithoutWhereRule;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.logical.SqlNotNullWithoutDefaultRule;
import ru.akvine.zond.rules.performance.DuplicateSqlIndexRule;
import ru.akvine.zond.rules.performance.SqlIndexWithoutConcurrentlyRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class SqlMigrationReviewRegressionTest {
    @TempDir
    public Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"BLOCKED_CREDENTIALS", "REGISTRATION_ACTION", "OTP_COUNTER", "AUTH_ACTION",
            "ACCESS_RESTORE_ACTION", "PROFILE_DELETE_ACTION", "PROFILE_CHANGE_EMAIL_ACTION",
            "PROFILE_CHANGE_PASSWORD_ACTION"})
    public void preservesRenameAndNarrowingButNotWideningAfterRename(String table) {
        ProjectFixture project = new ProjectFixture(directory).write("db/changelog/migration-oracle.sql", """
                --liquibase formatted sql
                --changeset team:1
                CREATE TABLE %1$s (ID NUMBER(22) PRIMARY KEY, PHONE VARCHAR2 (16) NOT NULL);
                CREATE UNIQUE INDEX IX_PHONE ON %1$s (PHONE);
                --changeset team:2 context:"bank and !dev"
                ALTER TABLE %1$s ADD BANK_ID VARCHAR2(100) DEFAULT 'bank' NOT NULL;
                --changeset team:3
                ALTER TABLE %1$s RENAME COLUMN PHONE TO LOGIN;
                ALTER TABLE %1$s MODIFY LOGIN VARCHAR2(255);
                --changeset team:4
                ALTER TABLE %1$s MODIFY LOGIN VARCHAR2(30);
                """.formatted(table));

        assertThat(project.check(new SqlBreakingChangeRule())).extracting(Violation::line).containsExactly(8, 11);
    }

    @Test
    public void comparesOracleAliasesAndRetainsOtherTypeChanges() {
        ProjectFixture project = new ProjectFixture(directory).write("db/oracle/changelog.sql", """
                --liquibase formatted sql
                --changeset team:1
                CREATE TABLE API_TRANSACTION (TRANSACTION_STATE VARCHAR2(20), ERROR_MESSAGE VARCHAR(256));
                --changeset team:2
                ALTER TABLE API_TRANSACTION MODIFY TRANSACTION_STATE VARCHAR2(256);
                ALTER TABLE API_TRANSACTION MODIFY ERROR_MESSAGE VARCHAR2 (512);
                ALTER TABLE API_TRANSACTION MODIFY TRANSACTION_STATE VARCHAR2(512 BYTE);
                ALTER TABLE API_TRANSACTION MODIFY ERROR_MESSAGE CLOB;
                ALTER TABLE API_TRANSACTION MODIFY UNKNOWN_COL VARCHAR2(1024);
                """);

        assertThat(project.check(new SqlBreakingChangeRule())).extracting(Violation::line).containsExactly(7, 8, 9);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ALTER TABLE bugs DROP COLUMN note;",
            "DROP TABLE bugs;",
            "ALTER TABLE bugs MODIFY (note VARCHAR2(1000));",
            "ALTER SESSION SET CURRENT_SCHEMA = other;",
            "ALTER TABLE bugs MODIFY note VARCHAR2(64 CHAR);",
            "ALTER TABLE bugs MODIFY note CLOB;"
    })
    public void neverReusesStaleOrIncompatibleWidth(String change) {
        ProjectFixture project = new ProjectFixture(directory).write("db/oracle/changelog.sql", """
                --liquibase formatted sql
                --changeset team:1
                CREATE TABLE bugs (note VARCHAR2(10));
                --changeset team:2
                %s
                --changeset team:3
                ALTER TABLE bugs MODIFY note VARCHAR2(300);
                """.formatted(change));

        assertThat(project.check(new SqlBreakingChangeRule())).extracting(Violation::line).contains(7);
    }

    @Test
    public void requiresKnownUnconditionalWidthAndAPlainTypeChange() {
        ProjectFixture project = new ProjectFixture(directory).write("db/postgresql/changelog.sql", """
                --liquibase formatted sql
                --changeset team:1
                ALTER TABLE tasks ADD COLUMN title VARCHAR(50);
                --changeset team:2 context:development
                ALTER TABLE tasks ADD COLUMN notes VARCHAR(80);
                --changeset team:3
                ALTER TABLE tasks ALTER COLUMN title TYPE VARCHAR(90);
                ALTER TABLE tasks ALTER COLUMN title TYPE VARCHAR(120) USING trim(title);
                ALTER TABLE tasks ALTER COLUMN notes TYPE VARCHAR(100);
                ALTER TABLE other.tasks ALTER COLUMN title TYPE VARCHAR(300);
                """);

        assertThat(project.check(new SqlBreakingChangeRule())).extracting(Violation::line).containsExactly(8, 9, 10);
    }

    @Test
    public void doesNotInferOracleAliasesForMySql() {
        ProjectFixture project = new ProjectFixture(directory).write("db/mysql/changelog.sql", """
                --liquibase formatted sql
                --changeset team:1
                CREATE TABLE users (login VARCHAR(16) NOT NULL);
                --changeset team:2
                ALTER TABLE users MODIFY login VARCHAR(255);
                """);

        assertThat(project.check(new SqlBreakingChangeRule())).extracting(Violation::line).containsExactly(5);
    }

    @Test
    public void detectsCopyOfIndexTargetInNextLiquibaseChangeSet() {
        ProjectFixture project = new ProjectFixture(directory).write("db/postgresql/changelog.sql", """
                --liquibase formatted sql
                --changeset team:7
                CREATE TABLE TABLE_PROCESS_ENTITY (ID BIGINT NOT NULL PRIMARY KEY);
                CREATE UNIQUE INDEX TABLE_PROCESS_ENTITY_ID_INDX ON TABLE_PROCESS_ENTITY (ID);
                --changeset team:8
                --precondition-sql-check expectedResult:0 select count(*) from information_schema.tables
                CREATE TABLE TABLE_ENTITY (ID BIGINT NOT NULL PRIMARY KEY);
                CREATE UNIQUE INDEX TABLE_ENTITY_ID_INDX ON TABLE_PROCESS_ENTITY (ID);
                CREATE UNIQUE INDEX CORRECT_INDX ON TABLE_ENTITY (ID);
                """);

        List<Violation> violations = project.check(new DuplicateSqlIndexRule());
        assertThat(violations).extracting(Violation::line).containsExactly(8);
        assertThat(violations.get(0).message()).contains("table_process_entity_id_indx", "table_entity_id_indx", "4");
        assertThat(project.check(new SqlIndexWithoutConcurrentlyRule())).extracting(Violation::line).containsExactly(8);
    }

    @Test
    public void comparesOnlyMatchingIndexDefinitionsAndDeploymentContexts() {
        ProjectFixture project = new ProjectFixture(directory).write("db/postgresql/changelog.sql", """
                --liquibase formatted sql
                --changeset team:1 context:test
                create index test_idx on app.jobs (id, state);
                --changeset team:2 context:prod
                create index jobs_idx on app.jobs (id, state);
                create index if not exists jobs_idx on app.jobs (id, state);
                create index archived_idx on archive.jobs (id, state);
                create unique index unique_idx on app.jobs (id, state);
                create index reversed_idx on app.jobs (state, id);
                create index ordered_idx on app.jobs (id desc, state);
                create index filtered_idx on app.jobs (id, state) where state = 'READY';
                create index expression_idx on app.jobs (id, lower(state));
                create index extended_idx on app.jobs (id, state) include (name);
                create index using_idx on app.jobs using brin (id, state);
                create index concurrently copied_idx on APP.JOBS(ID,STATE);
                """);

        assertThat(project.check(new DuplicateSqlIndexRule())).extracting(Violation::line).containsExactly(15);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "drop index concurrently if exists old_idx;",
            "drop index old_idx on jobs;",
            "alter table jobs drop index old_idx;",
            "drop table jobs; create table jobs (id int);",
            "alter table jobs drop column id; alter table jobs add id bigint;",
            "set search_path to elsewhere;"
    })
    public void doesNotReportReplacementAfterRemovalOrSchemaSwitch(String change) {
        ProjectFixture project = new ProjectFixture(directory).write("db/migration/V2__idx.sql", """
                create index old_idx on jobs (id);
                %s
                create index new_idx on jobs (id);
                """.formatted(change));
        assertThat(project.check(new DuplicateSqlIndexRule())).isEmpty();
    }

    @Test
    public void recognizesOnlineRebuildAndKeepsSubsequentDuplicate() {
        ProjectFixture project = new ProjectFixture(directory).write("db/migration/V2__idx.sql", """
                create index obsolete on jobs (id);
                create index concurrently current_idx on jobs (id);
                drop index obsolete;
                create index duplicate_idx on jobs (id);
                """);
        List<Violation> violations = project.check(new DuplicateSqlIndexRule());
        assertThat(violations).extracting(Violation::line).containsExactly(4);
        assertThat(violations.get(0).message()).contains("current_idx").doesNotContain("obsolete");
    }

    @Test
    public void retainsRisksForOldDataEvenForIntentionalBackfills() {
        ProjectFixture project = new ProjectFixture(directory).write("db/migration/V3__change.sql", """
                ALTER TABLE cards ADD client_id BIGINT NOT NULL;
                ALTER TABLE cards ADD state VARCHAR(10) DEFAULT 'ready' NOT NULL;
                UPDATE cards SET name = replace(name, ' and uniq.', '');
                UPDATE cards SET type_id = (SELECT id FROM types WHERE types.code = cards.code);
                UPDATE cards SET code = 1 WHERE code IS NULL;
                ALTER TABLE cards DROP COLUMN created_by;
                TRUNCATE TABLE public.rules;
                INSERT INTO public.rules VALUES (1, 'default');
                """);

        assertThat(project.check(new SqlNotNullWithoutDefaultRule())).extracting(Violation::line).containsExactly(1);
        assertThat(project.check(new SqlChangeWithoutWhereRule())).extracting(Violation::line).containsExactly(3, 4);
        assertThat(project.check(new SqlDestructiveStatementRule())).extracting(Violation::line).containsExactly(6, 7);
    }
}
