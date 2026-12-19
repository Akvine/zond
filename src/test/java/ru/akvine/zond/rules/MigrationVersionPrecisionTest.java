package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.FlywayVersion;
import ru.akvine.zond.rules.files.MigrationPlan;
import ru.akvine.zond.rules.logical.InvalidTableDefinitionRule;
import ru.akvine.zond.rules.logical.SqlBreakingChangeRule;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.logical.SqlNotNullWithoutDefaultRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class MigrationVersionPrecisionTest {
    @TempDir
    public Path directory;

    public ProjectFixture migration(String sql) {
        return new ProjectFixture(directory).write("db/migration/V2__prepare.sql", sql);
    }

    @Test
    public void reconstructsAParticularFlywayVersionWithoutUndoRepeatableOrOtherModule() {
        ScanContext context = migration("create table tasks (code varchar(12));")
                .write("db/migration/V10__rename.sql", "alter table tasks rename column code to ref;")
                .write("db/migration/U10__undo.sql", "drop table tasks;")
                .write("db/migration/R__repeat.sql", "alter table tasks rename column ref to current_code;")
                .write("other/db/migration/V3__init.sql", "create table others(id integer);").context();
        MigrationPlan plan = MigrationPlan.of(context);
        Path path = directory.resolve("db/migration");
        DbSchema v2 = plan.atVersion(path, new FlywayVersion(List.of("2"))).orElseThrow();
        DbSchema v10 = plan.atVersion(path, new FlywayVersion(List.of("10"))).orElseThrow();
        assertThat(v2.find("tasks").orElseThrow().find("code")).isPresent();
        assertThat(v2.find("others")).isEmpty();
        assertThat(v10.find("tasks").orElseThrow().find("ref")).isPresent();
        assertThat(DbSchema.of(context).find("tasks").orElseThrow().find("current_code")).isPresent();
        assertThat(plan.atVersion(path, new FlywayVersion(List.of("3")))).isEmpty();
    }

    @Test
    public void checksIndexesAgainstTheSchemaAtThatVersionOnly() {
        ProjectFixture project = migration("create table tasks (id int);")
                .write("db/migration/V3__index.sql", "create index ix on tasks(code);")
                .write("db/migration/V4__column.sql", "alter table tasks add code text;")
                .write("db/migration/V5__index.sql", "create index ix2 on tasks(code);")
                .write("audit/db/migration/V6__index.sql", "create index ix3 on tasks(missing);");
        assertThat(project.lines(new InvalidTableDefinitionRule())).containsExactly("V3__index.sql:1");
    }

    @Test
    public void interleavesXmlIncludesAndLocalChangesAtTheirRealPositions() {
        ScanContext context = new ProjectFixture(directory)
                .write("db/master.xml", """
                        <databaseChangeLog>
                          <changeSet id="one" author="qa"><createTable tableName="tasks">
                            <column name="code" type="int"/>
                          </createTable></changeSet>
                          <include file="part.sql" relativeToChangelogFile="true"/>
                          <changeSet id="two" author="qa">
                            <renameColumn tableName="tasks" oldColumnName="ref" newColumnName="label"/>
                          </changeSet>
                        </databaseChangeLog>
                        """)
                .write("db/part.sql", """
                        --liquibase formatted sql
                        --changeset qa:included
                        alter table tasks rename column code to ref;
                        """).context();
        MigrationPlan plan = MigrationPlan.of(context);
        Path master = directory.resolve("db/master.xml");
        DbSchema initial = plan.afterChangeSet(master, "qa", "one").orElseThrow();
        DbSchema included = plan.afterChangeSet(directory.resolve("db/part.sql"), "qa", "included").orElseThrow();
        DbSchema last = plan.afterChangeSet(master, "qa", "two").orElseThrow();
        assertThat(initial.find("tasks").orElseThrow().find("code")).isPresent();
        assertThat(included.find("tasks").orElseThrow().find("ref")).isPresent();
        assertThat(last.find("tasks").orElseThrow().find("label")).isPresent();
        assertThat(DbSchema.of(context).find("tasks").orElseThrow().find("label")).isPresent();
        assertThat(plan.afterChangeSet(master, "someone-else", "two")).isEmpty();
    }

    @Test
    public void reportsMissingFillAcrossNumericallyOrderedVersionsAndKeepsEvidenceOfInsertedRows() {
        ProjectFixture project = migration("alter table tasks add state text;")
                .write("db/migration/V1__seed.sql", """
                        create table tasks (id int);
                        insert into tasks(id) values(1);
                        """)
                .write("db/migration/V10__finish.sql", "alter table tasks alter column state set not null;");
        assertThat(project.check(new SqlNotNullWithoutDefaultRule())).singleElement().satisfies(issue -> {
            assertThat(issue.file().getFileName().toString()).isEqualTo("V10__finish.sql");
            assertThat(issue.message()).contains("state", "V1__seed.sql:2", "V2__prepare.sql:1");
        });
    }

    @Test
    public void followsTablesAndColumnsThroughRenamesBeforeAddingTheConstraint() {
        ProjectFixture project = migration("alter table tasks add code int;")
                .write("db/migration/V3__next.sql", """
                        alter table tasks rename column code to task_code;
                        alter table tasks rename to jobs;
                        alter table jobs alter column task_code set not null;
                        """);
        assertThat(project.check(new SqlNotNullWithoutDefaultRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("task_code", "V2__prepare.sql:1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"update tasks set code = 123;", "update tasks set code=123 where code is null;",
            "truncate table tasks;", "call external_fill();", "alter table tasks drop column code;",
            "drop table tasks; create table tasks(code int);"})
    public void discardsStaleEvidenceOfUnfilledValues(String action) {
        ProjectFixture project = migration("alter table tasks add code int;")
                .write("db/migration/V3__fill.sql", action)
                .write("db/migration/V5__finish.sql", "alter table tasks alter column code set not null;");
        assertThat(project.check(new SqlNotNullWithoutDefaultRule())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"update tasks set other=1;", "update tasks set code=1 where active=true;",
            "update tasks set code=null;", "update tasks set code=code;", "update staging.tasks set code=1;"})
    public void distinguishesPartialAndUnrelatedWrites(String action) {
        ProjectFixture project = migration("alter table tasks add code int;")
                .write("db/migration/V3__fill.sql", action)
                .write("db/migration/V5__finish.sql", "alter table tasks alter column code set not null;");
        assertThat(project.check(new SqlNotNullWithoutDefaultRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("code"));
    }

    @Test
    public void avoidsCombiningAmbiguousVersionsOrDifferentRoots() {
        ScanContext context = migration("alter table tasks add code int;")
                .write("db/migration/V02_0__duplicate.sql", "select 1;")
                .write("db/migration/V3__finish.sql", "alter table tasks alter column code set not null;")
                .write("orders/db/migration/V4__finish.sql", "alter table tasks alter column code set not null;")
                .context();
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).isEmpty();
        assertThat(MigrationPlan.of(context).atVersion(directory.resolve("db/migration"),
                new FlywayVersion(List.of("2")))).isEmpty();
    }

    @Test
    public void comparesConsecutiveTypeContractsIncludingRenamesAndNarrowing() {
        ProjectFixture project = migration("create table tasks(code varchar(32));")
                .write("application.properties", "spring.datasource.url=jdbc:postgresql://localhost/app")
                .write("db/migration/V3__rename.sql", "alter table tasks rename column code to name;")
                .write("db/migration/V4__expand.sql", "alter table tasks alter column name type varchar(255);")
                .write("db/migration/V5__contract.sql", "alter table tasks alter column name type varchar(48);");
        List<Violation> issues = project.check(new SqlBreakingChangeRule());
        assertThat(issues).extracting(issue -> issue.file().getFileName().toString())
                .containsExactly("V3__rename.sql", "V5__contract.sql");
        assertThat(issues.getLast().message()).contains("varchar(255)", "varchar(48)");
    }

    @Test
    public void distinguishesRollingClientsAndDropsFromUnrelatedTables() {
        ProjectFixture project = migration("""
                alter table tasks rename column code to title;
                alter table tasks drop column legacy;
                alter table staff drop column legacy;
                """)
                .source("Task.java", """
                        @Entity @Table(name="tasks") class Task {
                            @Column(name="code") String oldCode;
                            @Column(name="title") String currentTitle;
                            @Column(name="legacy") String legacy;
                        }
                        """);
        assertThat(project.check(new SqlBreakingChangeRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("Task.oldCode", "Task.currentTitle"));
        assertThat(project.check(new SqlDestructiveStatementRule())).extracting(Violation::message).satisfiesExactly(
                first -> assertThat(first).contains("Task.legacy"),
                second -> assertThat(second).doesNotContain("Task.legacy"));
    }
}
