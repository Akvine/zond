package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.logical.SqlBreakingChangeRule;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.logical.SqlNotNullWithoutDefaultRule;
import ru.akvine.zond.rules.performance.SqlForeignKeyWithoutIndexRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class LiquibaseFilterPrecisionTest {
    @TempDir
    public Path directory;

    public ProjectFixture sql(String script) {
        return new ProjectFixture(directory).write("db/changelog/changelog.sql", "--liquibase formatted sql\n" + script);
    }

    public ProjectFixture xml(String script) {
        return new ProjectFixture(directory).write("db/changelog/master.xml",
                "<databaseChangeLog>\n" + script + "\n</databaseChangeLog>");
    }

    @Test
    public void selectsByContextExpressionRuntimeLabelFilterAndDatabaseTogether() {
        ProjectFixture project = sql("""
                --changeset qa:1 context:"prod AND (!bulk OR repair)" labels:release,eu dbms:postgresql
                drop table matches;
                --changeset qa:2 context:"prod and bulk"
                drop table no_context;
                --changeset qa:3 contextFilter:"staging,dev"
                drop table no_filter;
                --changeset qa:4 labels:release,experimental
                drop table wrong_label;
                --changeset qa:5 dbms:!postgresql
                drop table excluded;
                --changeset qa:6 dbms:mysql,oracle
                drop table incompatible;
                --changeset qa:7
                drop table no_labels;
                """)
                .write("application.properties", """
                        spring.datasource.url=jdbc:postgresql://localhost/app
                        spring.liquibase.contexts=prod,eu
                        spring.liquibase.label-filter=release AND !experimental
                        """);
        assertThat(project.check(new SqlDestructiveStatementRule())).extracting(Violation::line)
                .containsExactly(3, 15);
    }

    @Test
    public void appliesProfileGroupsAndYamlDocumentOverrides() {
        ProjectFixture project = sql("""
                --changeset qa:1 context:dev
                drop table dev_only;
                --changeset qa:2 context:eu
                drop table eu_only;
                """)
                .write("application.yaml", """
                        spring:
                          profiles:
                            active: production
                            group:
                              production: europe
                          liquibase:
                            contexts: dev
                        ---
                        spring:
                          config:
                            activate:
                              on-profile: europe
                          liquibase:
                            contexts: eu
                        """);
        assertThat(project.check(new SqlDestructiveStatementRule())).extracting(Violation::line).containsExactly(5);
    }

    @Test
    public void doesNotInferTheDatabaseFromAnOpaqueJdbcWrapper() {
        ProjectFixture project = sql("""
                --changeset qa:1 dbms:postgresql
                drop table archive;
                """).write("application.properties", "spring.datasource.url=jdbc:proxy:postgresql://localhost/app");
        assertThat(project.check(new SqlDestructiveStatementRule())).hasSize(1);
    }

    @Test
    public void appliesExplicitLabelSelectionToUnlabelledSets() {
        ProjectFixture project = sql("""
                --changeset qa:1
                drop table no_labels;
                --changeset qa:2 labels:blue
                drop table blue_only;
                --changeset qa:3 labels:green
                drop table green_only;
                """).write("application.properties", "spring.liquibase.label-filter=@green");
        assertThat(project.check(new SqlDestructiveStatementRule())).extracting(Violation::line).containsExactly(7);
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod and (", "prod or #{context}", "dev ??", "dev and", "(unknown"})
    public void neverExcludesAChangeForUnresolvedSyntax(String filter) {
        ProjectFixture project = sql("""
                --changeset qa:1 context:"%s"
                drop table unknown;
                """.formatted(filter)).write("application.properties", "spring.liquibase.contexts=prod");
        assertThat(project.check(new SqlDestructiveStatementRule())).hasSize(1);
    }

    @Test
    public void retainsCandidatesWhenFiltersAreMissingDynamicOrProfileDependent() {
        ProjectFixture project = sql("""
                --changeset qa:1 context:blue labels:release
                drop table unknown;
                """);
        assertThat(project.check(new SqlDestructiveStatementRule())).hasSize(1);
        project.write("application.properties", "spring.liquibase.contexts=" + "$" + "{DEPLOYMENT:green}");
        assertThat(project.check(new SqlDestructiveStatementRule())).hasSize(1);
        project.write("application.properties", "spring.liquibase.contexts=green")
                .write("application-prod.properties", "spring.liquibase.contexts=blue");
        assertThat(project.check(new SqlDestructiveStatementRule())).hasSize(1);
    }

    @Test
    public void filtersFinalSchemaAndForeignKeysUsingTheSameSelectedScripts() {
        ScanContext context = sql("""
                --changeset qa:initial
                create table orders(id bigint primary key, customer_id bigint references customers(id));
                --changeset qa:demo context:demo
                create index demo_idx on orders(customer_id);
                alter table orders rename column customer_id to bad_name;
                --changeset qa:prod context:prod
                alter table orders add reference_id varchar(64);
                """).write("application.properties", "spring.liquibase.contexts=prod").context();
        DbSchema.Table orders = DbSchema.of(context).find("orders").orElseThrow();
        assertThat(orders.find("reference_id")).isPresent();
        assertThat(orders.find("customer_id")).isPresent();
        assertThat(orders.find("bad_name")).isEmpty();
        assertThat(new SqlBreakingChangeRule().checkContext(context)).isEmpty();
        assertThat(new SqlForeignKeyWithoutIndexRule().checkContext(context)).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("customer_id"));
    }

    @Test
    public void appliesConditionalIncludesWithoutResurrectingNestedChildrenAsRoots() {
        ProjectFixture project = xml("""
                <include file="disabled.xml" relativeToChangelogFile="true" contextFilter="demo"/>
                <include file="prod.yaml" relativeToChangelogFile="true" context="prod" labels="v2"/>
                """)
                .write("db/changelog/disabled.xml", """
                        <databaseChangeLog>
                          <include file="skip.sql" relativeToChangelogFile="true"/>
                        </databaseChangeLog>
                        """)
                .write("db/changelog/skip.sql", "drop table skipped;")
                .write("db/changelog/prod.yaml", """
                        databaseChangeLog:
                          - changeSet:
                              id: qa
                              author: admin
                              context: prod
                              labels: release
                              changes:
                                - dropTable:
                                    tableName: active
                          - changeSet:
                              id: unused
                              author: admin
                              context: dev
                              changes:
                                - dropTable:
                                    tableName: inactive
                        """)
                .write("application.properties", """
                        spring.liquibase.contexts=prod
                        spring.liquibase.label-filter=v2 and release
                        """);
        assertThat(project.check(new SqlDestructiveStatementRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("active").doesNotContain("inactive"));
    }

    @Test
    public void nestedAndProvesAnEmptyTableButDoesNotProtectAnotherTableOrChangeSet() {
        ProjectFixture project = xml("""
                <changeSet id="one" author="qa">
                  <preConditions onFail="MARK_RAN">
                    <and>
                        <rowCount tableName="tasks" expectedRows="0"/>
                        <sqlCheck expectedResult="0">SELECT COUNT(*) FROM clients</sqlCheck>
                    </and>
                  </preConditions>
                  <dropTable tableName="clients"/>
                  <dropTable tableName="tasks"/>
                  <dropTable tableName="staff"/>
                </changeSet>
                <changeSet id="two" author="qa"><dropTable tableName="tasks"/></changeSet>
                """);
        assertThat(project.check(new SqlDestructiveStatementRule())).extracting(Violation::line)
                .containsExactly(11, 13);
    }

    @Test
    public void recognizesYamlRowCountAndDiscardsWarningOnlyGuards() {
        ProjectFixture project = new ProjectFixture(directory).write("db/changelog/changelog.yaml", """
                databaseChangeLog:
                  - changeSet:
                      id: one
                      author: qa
                      preConditions:
                        - onFail: HALT
                        - rowCount:
                            tableName: tasks
                            expectedRows: 0
                      changes:
                        - dropTable:
                            tableName: tasks
                  - changeSet:
                      id: two
                      author: qa
                      preConditions:
                        - onError: WARN
                        - sqlCheck:
                            expectedResult: 0
                            sql: select count(*) from clients
                      changes:
                        - dropTable:
                            tableName: clients
                """);
        assertThat(project.check(new SqlDestructiveStatementRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("clients"));
    }

    @Test
    public void verifiesNullsForTheGuardedColumnOnly() {
        ProjectFixture project = sql("""
                --changeset qa:1
                alter table tasks add first_name text;
                alter table tasks add last_name text;
                --changeset qa:2
                --preconditions onFail:HALT
                --precondition-sql-check expectedResult:0 select count(*) from tasks where first_name is null;
                alter table tasks alter column first_name set not null;
                alter table tasks alter column last_name set not null;
                """);
        assertThat(project.check(new SqlNotNullWithoutDefaultRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("last_name"));
    }

    @Test
    public void inactiveBackfillCannotEraseEvidenceFromAnEarlierChangeSet() {
        ProjectFixture project = xml("""
                <changeSet id="one" author="qa">
                  <addColumn tableName="tasks"><column name="name" type="text"/></addColumn>
                </changeSet>
                <changeSet id="two" author="qa" context="dev">
                  <update tableName="tasks"><column name="name" value="sample"/></update>
                </changeSet>
                <changeSet id="three" author="qa">
                  <addNotNullConstraint tableName="tasks" columnName="name"/>
                </changeSet>
                """).write("application.properties", "spring.liquibase.contexts=prod");
        assertThat(project.check(new SqlNotNullWithoutDefaultRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("name"));
    }
}
