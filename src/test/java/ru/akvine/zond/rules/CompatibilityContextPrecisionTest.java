package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.SqlBreakingChangeRule;
import ru.akvine.zond.rules.performance.DuplicateSqlIndexRule;
import ru.akvine.zond.rules.performance.SqlIndexWithoutConcurrentlyRule;
import ru.akvine.zond.rules.support.MigrationHistory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class CompatibilityContextPrecisionTest {
    @TempDir
    public Path directory;

    public ProjectFixture migration(String sql) {
        return new ProjectFixture(directory).write("db/postgresql/changelog.sql", sql);
    }

    @Test
    public void distinguishesLegacyFromCurrentMappingsWithoutSuppressingRollingDeploymentRisk() {
        ProjectFixture project = migration("""
                alter table clients rename column phone to login;
                alter table orders rename column total to amount;
                alter table jobs alter column payload type text;
                """)
                .source("Models.java", """
                        @Entity @Table(name="CLIENTS") class Client {
                            @Column(name="LOGIN") String login;
                        }
                        @Entity @Table(name="ORDERS") class Order {
                            @Column(name="TOTAL") int previous;
                            @Column(name="AMOUNT") int current;
                        }
                        @Entity @Table(name="JOBS") class Job {
                            @Lob @Column(name="PAYLOAD") String payload;
                        }
                        """);
        List<Violation> findings = project.check(new SqlBreakingChangeRule());
        assertThat(findings).extracting(Violation::line).containsExactly(1, 2, 3);
        assertThat(findings.get(0).message()).contains("Новое имя", "Client.login");
        assertThat(findings.get(1).message()).contains("старое имя", "Order.previous");
        assertThat(findings.get(2).message()).contains("Job.payload", "@Lob");
    }

    @Test
    public void honorsNativeQueryWithOldNameDespiteAnUpdatedEntityAndIgnoresAnotherTable() {
        ProjectFixture project = migration("alter table clients rename column phone to login;")
                .source("Dao.java", """
                        @Entity @Table(name="clients") class Client {
                            @Column(name="login") String login;
                        }
                        @Entity @Table(name="operators") class Staff {
                            @Column(name="phone") String phone;
                        }
                        class Dao {
                            void read(JdbcTemplate jdbc) {
                                jdbc.queryForList("select %s from clients".formatted("phone"));
                            }
                        }
                        """);
        assertThat(project.check(new SqlBreakingChangeRule())).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("старое имя", "Dao.java").doesNotContain("Staff.phone"));
    }

    @Test
    public void followsNewTablesAndColumnsAcrossSeveralRenamesOnlyWithinOneChangeSet() {
        ProjectFixture project = migration("""
                --liquibase formatted sql
                --changeset team:1
                create table drafts (id bigint);
                alter table drafts rename to work;
                alter table work rename column id to key_id;
                alter table orders add column tmp varchar(16);
                alter table orders rename column tmp to description;
                alter table orders alter column description type text;
                create index first_idx on work (key_id);
                --changeset team:2
                alter table work rename column key_id to id;
                alter table orders rename column description to summary;
                create index second_idx on work (id);
                """);
        assertThat(project.check(new SqlBreakingChangeRule())).extracting(Violation::line).containsExactly(11, 12);
        assertThat(project.check(new SqlIndexWithoutConcurrentlyRule())).extracting(Violation::line).containsExactly(13);
    }

    @Test
    public void doesNotAssumeAConditionalTableCreationProvesAnEmptyTable() {
        ProjectFixture project = migration("""
                create table if not exists orders (id bigint);
                create index if not exists idx_orders on orders (id);
                alter table orders rename column id to order_id;
                """);
        assertThat(project.check(new SqlIndexWithoutConcurrentlyRule())).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(2);
            assertThat(issue.message()).contains("Если индекса ещё нет");
        });
        assertThat(project.check(new SqlBreakingChangeRule())).extracting(Violation::line).containsExactly(3);
    }

    @Test
    public void separatesQualifiedTablesAndInvalidatesUnqualifiedNamesAfterSearchPathSwitch() {
        ProjectFixture project = migration("""
                create table staging.jobs (id bigint);
                create index tmp_idx on staging.jobs (id);
                create index live_idx on live.jobs (id);
                alter table live.jobs rename column id to job_id;
                create table draft (id bigint);
                set search_path to live;
                create index existing_idx on draft (id);
                alter table draft rename column id to draft_id;
                """);
        assertThat(project.check(new SqlIndexWithoutConcurrentlyRule())).extracting(Violation::line).containsExactly(3, 7);
        assertThat(project.check(new SqlBreakingChangeRule())).extracting(Violation::line).containsExactly(4, 8);
    }

    @ParameterizedTest
    @ValueSource(strings = {"dbms:oracle", "dbms:!postgresql", "dbms:\"mysql, oracle\"", "dbms:none"})
    public void skipsOtherDatabaseChangeSetsOnly(String filter) {
        ProjectFixture project = migration("""
                --liquibase formatted sql
                --changeset t:1 %s
                create index not_pg on events (id);
                --changeset t:2 dbms:postgresql,oracle
                create index pg on events (id);
                --changeset t:3
                create index all_dbs on events (created);
                """.formatted(filter));
        assertThat(project.check(new SqlIndexWithoutConcurrentlyRule())).extracting(Violation::line).containsExactly(5, 7);
    }

    @Test
    public void honorsPostgresSpecificScriptsEvenIfOnlyLocalH2IsConfigured() {
        ProjectFixture project = migration("create index pg_idx on users (id);")
                .write("src/main/resources/application-local.properties", "spring.datasource.url=jdbc:h2:mem:test")
                .write("db/changelog/mixed.sql", """
                        --liquibase formatted sql
                        --changeset user:1 dbms:postgresql
                        create index pg_only on users (name);
                        --changeset user:2 dbms:h2
                        create index h2_only on users (id);
                        """);
        assertThat(project.lines(new SqlIndexWithoutConcurrentlyRule())).containsExactly("changelog.sql:1", "mixed.sql:3");
        assertThat(project.check(new SqlIndexWithoutConcurrentlyRule())).extracting(Violation::confidence)
                .containsOnly(Confidence.PROBABLE);
    }

    @Test
    public void distinguishesTemporaryConcurrentAndQuotedIndexTargets() {
        ProjectFixture project = migration("""
                create temp table stage (id bigint);
                create index work_idx on stage (id);
                create index concurrently safe_idx on events (id);
                create index "find on id" on only "event log" (id);
                create index on existing (id);
                """);
        assertThat(project.check(new SqlIndexWithoutConcurrentlyRule())).extracting(Violation::line).containsExactly(4, 5);
    }

    @Test
    public void identifiesPostgresBtreeDefaultsButKeepsDifferentOrderNullPlacementAndMethods() {
        ProjectFixture project = migration("""
                create index base_idx on tasks (state, created desc);
                create index equivalent on tasks using btree (state asc nulls last, created desc nulls first);
                create index swapped on tasks (created desc, state);
                create index different on tasks (state nulls first, created desc);
                create index method on tasks using brin (state, created desc);
                create index different_nulls on tasks (state, created desc nulls last);
                """);
        assertThat(project.check(new DuplicateSqlIndexRule())).extracting(Violation::line).containsExactly(2);
    }

    @Test
    public void doesNotImportPostgresBtreeDefaultsIntoOtherDialects() {
        ProjectFixture project = new ProjectFixture(directory).write("db/mysql/change.sql", """
                create index base_idx on tasks (state);
                create index explicit_idx on tasks using btree (state asc);
                create index second_idx on tasks (state);
                """);
        assertThat(project.check(new DuplicateSqlIndexRule())).extracting(Violation::line).containsExactly(3);
    }

    @Test
    public void keepsSameNamedIndexInUnrelatedSchemaAndExplainsCopyOfWrongTarget() {
        ProjectFixture project = migration("""
                --liquibase formatted sql
                --changeset team:1
                create unique index jobs_id on live.jobs (id);
                create unique index jobs_id on archive.jobs (id);
                drop index archive.jobs_id;
                --changeset team:2
                create table live.orders (id bigint);
                create unique index orders_id on live.jobs (id);
                create unique index current_archive on archive.jobs (id);
                """);
        assertThat(project.check(new DuplicateSqlIndexRule())).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(8);
            assertThat(issue.message()).contains("live.jobs", "live.orders", "jobs_id", "orders_id");
        });
    }

    @Test
    public void softensPastIndexBuildButNotCostsOfTwoSurvivingIndexes() throws IOException {
        ScanContext context = migration("""
                create index first_idx on orders (id);
                create index second_idx on orders (id);
                """).context();
        Path tracked = directory.resolve("db/postgresql/changelog.sql").toRealPath();
        context.indexes().project(MigrationHistory.History.class,
                () -> new MigrationHistory.History(Set.of(tracked)));
        assertThat(new SqlIndexWithoutConcurrentlyRule().checkContext(context)).extracting(Violation::errorLevel)
                .containsExactly(ErrorLevel.INFO, ErrorLevel.INFO);
        assertThat(new DuplicateSqlIndexRule().checkContext(context)).extracting(Violation::errorLevel)
                .containsExactly(ErrorLevel.MINOR);
    }

    @Test
    public void followsNumericFlywayOrderAcrossVersionsIncludingOnlineReplacement() {
        ProjectFixture project = new ProjectFixture(directory)
                .write("db/migration/V10__remaining.sql", """
                        drop index initial_idx;
                        create index extra_idx on orders (id);
                        """)
                .write("db/migration/V2__initial.sql", "create index initial_idx on orders (id);")
                .write("db/migration/V9__online.sql", "create index concurrently replacement_idx on orders (id);")
                .write("db/migration/U10__undo.sql", "drop index extra_idx;");
        assertThat(project.check(new DuplicateSqlIndexRule())).singleElement().satisfies(issue -> {
            assertThat(issue.file().getFileName().toString()).isEqualTo("V10__remaining.sql");
            assertThat(issue.line()).isEqualTo(2);
            assertThat(issue.message()).contains("extra_idx", "replacement_idx", "V9__online.sql:1")
                    .doesNotContain("initial_idx");
        });
    }

    @Test
    public void neverCombinesAmbiguousFlywayVersionsOrDifferentMigrationRoots() {
        ProjectFixture project = new ProjectFixture(directory)
                .write("db/migration/V1__one.sql", "create index first_idx on orders (id);")
                .write("db/migration/V01_0__two.sql", "create index other_idx on orders (id);")
                .write("module/db/migration/V2__new.sql", "create index extra_idx on orders (id);")
                .write("second/db/migration/V3__init.sql", "create index more_idx on orders (id);");
        assertThat(project.check(new DuplicateSqlIndexRule())).isEmpty();
    }

    @Test
    public void removesDuplicateIfALaterVersionActuallyDropsIt() {
        ProjectFixture project = new ProjectFixture(directory)
                .write("db/migration/V1__old.sql", """
                        create index first_idx on orders (id);
                        create index duplicate_idx on orders (id);
                        """)
                .write("db/migration/V2__fix.sql", "drop index duplicate_idx;");
        assertThat(project.check(new DuplicateSqlIndexRule())).isEmpty();
    }

    @Test
    public void doesNotAssociateSameTableNamesFromDifferentSchemasWithARename() {
        ProjectFixture project = migration("""
                alter table staging.users rename column old_name to new_name;
                alter table jobs rename column old_name to new_name;
                """)
                .source("Staff.java", """
                        @Entity @Table(name="users") class Staff {
                            @Column(name="old_name") String name;
                        }
                        class Dao {
                            void read(JdbcTemplate jdbc) {
                                jdbc.queryForList("select old_name from archive.jobs");
                            }
                        }
                        """);
        assertThat(project.check(new SqlBreakingChangeRule())).hasSize(2)
                .allSatisfy(issue -> assertThat(issue.message()).doesNotContain("Staff.name", "Staff.java"));
    }

    @Test
    public void excludesTemporaryColumnsAndRechecksPermanentNamesAfterDrop() {
        ProjectFixture project = migration("""
                create temporary table scratch (id int);
                alter table scratch rename column id to tmp_id;
                drop table scratch;
                alter table scratch rename column id to permanent_id;
                """);
        assertThat(project.check(new SqlBreakingChangeRule())).extracting(Violation::line).containsExactly(4);
    }
}
