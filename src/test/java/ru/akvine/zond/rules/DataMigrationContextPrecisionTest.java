package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.files.MigrationDataFlow;
import ru.akvine.zond.rules.logical.SqlChangeWithoutWhereRule;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.logical.SqlNotNullWithoutDefaultRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class DataMigrationContextPrecisionTest {
    @TempDir
    public Path directory;

    public ScanContext sql(String body) {
        return new ProjectFixture(directory).write("db/migration/V2__change.sql", body).context();
    }

    public ScanContext xml(String body) {
        return new ProjectFixture(directory).write("db/changelog/changelog.xml",
                "<databaseChangeLog>\n" + body + "\n</databaseChangeLog>").context();
    }

    @Test
    public void recognizesPristineTablesAndInvalidatesProofAtInsertion() {
        ScanContext context = sql("""
                create table accounts (id bigint primary key, old text);
                alter table accounts add owner_id bigint not null;
                alter table accounts drop column old;
                insert into accounts (id, owner_id) values (1, 2);
                alter table accounts add amount integer not null;
                alter table accounts drop column owner_id;
                update accounts set amount=3;
                update accounts set amount=4;
                """);
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(5);
        assertThat(new SqlDestructiveStatementRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(6);
        assertThat(new SqlChangeWithoutWhereRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(8);
    }

    @Test
    public void conditionalCreateAndDataLoadingCannotEstablishEmptiness() {
        ScanContext context = sql("""
                create table if not exists orders (id bigint);
                alter table orders add uuid varchar(64) not null;
                create table other as select * from orders;
                alter table other add code int not null;
                create table archive (id bigint);
                call import_archive();
                alter table archive add user_id bigint not null;
                """);
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(2, 4, 7);
    }

    @Test
    public void directCountOfEmptyTableProtectsOnlyTheMatchingChangeSet() {
        ScanContext context = sql("""
                --liquibase formatted sql
                --changeset team:one
                --preconditions onFail:MARK_RAN
                --precondition-sql-check expectedResult:0 select count(*) from orders;
                ALTER TABLE orders ADD owner bigint NOT NULL;
                --changeset team:two
                ALTER TABLE orders ADD status text NOT NULL;
                --changeset team:three
                --preconditions onFail:HALT
                --precondition-sql-check expectedResult:0 select count(*) from information_schema.columns where table_name='users';
                ALTER TABLE users ADD uuid text NOT NULL;
                --changeset team:four
                --preconditions onFail:WARN
                --precondition-sql-check expectedResult:0 select count(*) from items;
                ALTER TABLE items ADD ref bigint NOT NULL;
                --changeset team:five
                --preconditions onFail:HALT
                --precondition-sql-check expectedResult:0 select count(*) from public.orders;
                ALTER TABLE audit.orders ADD purged boolean NOT NULL;
                """);
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(7, 11, 15, 19);
    }

    @Test
    public void recognizesEmptyTablePreconditionInXmlAndRejectsNestedOrAndFilteredChecks() {
        ScanContext context = xml("""
                <changeSet id="one" author="qa">
                  <preConditions onFail="HALT"><sqlCheck expectedResult="0">SELECT COUNT(*) FROM users</sqlCheck></preConditions>
                  <addColumn tableName="users">
                    <column name="name" type="varchar(64)"><constraints nullable="false"/></column>
                  </addColumn>
                </changeSet>
                <changeSet id="two" author="qa">
                  <preConditions><or><sqlCheck expectedResult="0">select count(*) from users</sqlCheck></or></preConditions>
                  <dropColumn tableName="users" columnName="name"/>
                </changeSet>
                <changeSet id="three" author="qa">
                  <preConditions><sqlCheck expectedResult="0">select count(*) from users where active=true</sqlCheck></preConditions>
                  <dropTable tableName="users"/>
                </changeSet>
                """);
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).isEmpty();
        assertThat(new SqlDestructiveStatementRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(10, 14);
    }

    @Test
    public void reportsTwoStepNotNullWhenExistingRowsHaveNoValue() {
        ScanContext context = sql("""
                alter table orders add status text;
                alter table orders alter column status set not null;
                alter table orders add enabled boolean default false;
                alter table orders alter column enabled set not null;
                alter table orders add owner_id bigint;
                update orders set owner_id = 1;
                alter table orders alter column owner_id set not null;
                alter table orders add if not exists code integer;
                alter table orders alter column code set not null;
                """);
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(2);
            assertThat(issue.message()).contains("status");
        });
        assertThat(new SqlChangeWithoutWhereRule().checkContext(context)).isEmpty();
    }

    @Test
    public void recognizesLiquibaseDefaultNullValueAndDataLoadedBeforeConstraint() {
        ScanContext context = xml("""
                <changeSet id="one" author="qa">
                  <addColumn tableName="results"><column name="process_id" type="uuid"/></addColumn>
                  <addNotNullConstraint columnName="process_id" tableName="results"/>
                  <addColumn tableName="results"><column name="status" type="varchar(32)"/></addColumn>
                  <addNotNullConstraint tableName="results" columnName="status" defaultNullValue="DONE"/>
                  <addColumn tableName="results"><column name="cnt" type="int" defaultValueNumeric="0"/></addColumn>
                  <addNotNullConstraint tableName="results" columnName="cnt"/>
                  <addColumn tableName="results"><column name="owner_id" type="bigint"/></addColumn>
                  <sqlFile path="fill-owners.sql"/>
                  <addNotNullConstraint tableName="results" columnName="owner_id"/>
                </changeSet>
                """);
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(4);
            assertThat(issue.message()).contains("process_id");
        });
    }

    @Test
    public void honorsDefaultsInYamlAndResetsBetweenChanges() {
        ScanContext context = new ProjectFixture(directory).write("db/changelog/changelog.yaml", """
                databaseChangeLog:
                  - changeSet:
                      id: init
                      author: qa
                      changes:
                        - addColumn:
                            tableName: users
                            columns:
                              - column:
                                  name: changed
                                  type: boolean
                              - column:
                                  name: code
                                  type: int
                        - addNotNullConstraint:
                            tableName: users
                            columnName: changed
                            defaultNullValue: false
                        - addNotNullConstraint:
                            tableName: users
                            columnName: code
                """).context();
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("code"));
    }

    @Test
    public void doesNotTrustContextLabelsAfterAnInsertOrExternalImport() {
        ScanContext context = xml("""
                <changeSet author="qa" id="1">
                  <createTable tableName="items"><column name="id" type="bigint"/></createTable>
                  <insert tableName="items"><column name="id" valueNumeric="1"/></insert>
                </changeSet>
                <changeSet author="qa" id="2" context="postgresql">
                  <addColumn tableName="items"><column name="company_id" type="int"><constraints nullable="false"/></column></addColumn>
                </changeSet>
                """);
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("company_id"));
    }

    @Test
    public void scopesBackfillsToFreshColumnsWithoutTreatingLaterOverwritesAsInitialization() {
        ScanContext context = sql("""
                alter table public.orders add region text;
                update audit.orders set region='unknown';
                update public.orders set region=concat('one,', 'two');
                update public.orders set region='reset';
                alter table orders add enabled boolean;
                update orders set enabled=true, old_setting=false;
                alter table orders add state text;
                update orders set state='a,b';
                """);
        assertThat(new SqlChangeWithoutWhereRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(2, 4, 6);
    }

    @Test
    public void resetsBackfillsAndReloadsAtIndependentChangeSets() {
        ScanContext context = sql("""
                --liquibase formatted sql
                --changeset qa:1
                alter table events add code int;
                delete from statuses;
                --changeset qa:2
                insert into statuses values(1);
                update events set code=2;
                delete from flags;
                insert into flags values(3);
                """);
        assertThat(new SqlChangeWithoutWhereRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(4, 7);
    }

    @Test
    public void distinguishesDestructiveCommandsFromConstraintAndLiteralText() {
        ScanContext context = sql("""
                alter table orders alter column code drop default;
                alter table orders add note text default 'drop column price';
                alter table orders drop key idx;
                alter table orders drop check chk_total;
                alter table orders drop constraint fk_account;
                alter table orders drop column "Archived";
                alter table orders add enabled boolean, drop column expired;
                truncate table public.rules;
                insert into public.rules values(1);
                """);
        assertThat(new SqlDestructiveStatementRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(6, 7, 8);
        assertThat(new SqlDestructiveStatementRule().checkContext(context).getLast().message())
                .contains("пользовательские записи");
    }

    @Test
    public void sameTableNameInAnEarlierCreateDoesNotExcuseALaterDrop() {
        ScanContext context = sql("""
                create table jobs(id int);
                insert into jobs values (1);
                drop table if exists jobs;
                drop table if exists tags;
                create table tags(id int);
                """);
        assertThat(new SqlDestructiveStatementRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(3, 4);
    }

    @Test
    public void explainsLanguageUpdatesAndScalarSubqueries() {
        ScanContext context = sql("""
                update rules set name=replace(name, 'pattern', '');
                update orders set type=(select id from types where name=orders.type);
                """);
        assertThat(new SqlChangeWithoutWhereRule().checkContext(context)).extracting(Violation::message).satisfiesExactly(
                first -> assertThat(first).contains("REPLACE"),
                second -> assertThat(second).contains("вложенной выборки"));
    }

    @Test
    public void separateContextInitializersAreRecognizedButRepeatedWritesStillReport() {
        ScanContext context = sql("""
                --liquibase formatted sql
                --changeset qa:1
                alter table orders add zone varchar(64) default 'pending' not null;
                create index zone_index on orders(zone);
                --changeset qa:2 context:"east and !bulk"
                update orders set zone='east';
                --changeset qa:3 context:"west and !bulk"
                update orders set zone='west';
                --changeset qa:4 context:"west and !bulk"
                update orders set zone='reset';
                --changeset qa:5 context:"north"
                update orders set zone='late';
                """);
        assertThat(new SqlChangeWithoutWhereRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(10, 12);
    }

    @Test
    public void contextNameAloneDoesNotProveAbsenceOfRowsOrBackfill() {
        ScanContext context = sql("""
                --liquibase formatted sql
                --changeset qa:1
                create table orders(id bigint);
                --changeset qa:2 context:test
                alter table orders add owner_id bigint not null;
                --changeset qa:3 context:west
                update orders set id=1;
                --changeset qa:4 context:east
                update orders set owner_id=4;
                """);
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(5);
        assertThat(new SqlChangeWithoutWhereRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(7, 9);
    }

    @Test
    public void recreationOfBootstrapSchemaAndVersionedMigrationHaveDifferentConsequences() {
        ScanContext context = new ProjectFixture(directory)
                .write("schema.sql", "drop table if exists tags; create table tags(id int);")
                .write("db/migration/V10__reset.sql", "drop table if exists tags; create table tags(id int);")
                .write("db/changelog/changelog.sql", """
                        --liquibase formatted sql
                        --changeset qa:1
                        drop table if exists tags;
                        create table tags(id int);
                        """).context();
        assertThat(new SqlDestructiveStatementRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(1, 3);
    }

    @Test
    public void storesOnlyInsertHeaderAfterReloadAndDoesNotJumpOverOtherStatements() {
        ScanContext context = sql("""
                delete from customers;
                select count(*) from archive;
                insert into customers values(1);
                truncate table roles;
                insert into roles values ('a long literal not needed by the index');
                insert into roles values ('another long literal');
                """);
        assertThat(MigrationDataFlow.of(context).getFirst().steps()).extracting(step -> step.statement().text())
                .containsExactly("delete from customers", "truncate table roles", "insert into roles");
        assertThat(new SqlChangeWithoutWhereRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(1);
    }

    @Test
    public void defaultNullDoesNotPopulateAColumnBeforeAddingTheConstraint() {
        ScanContext context = sql("""
                alter table jobs add task_type varchar(32) default null;
                alter table jobs alter column task_type set not null;
                alter table jobs add status varchar(32) default 'null';
                alter table jobs alter column status set not null;
                """);
        assertThat(new SqlNotNullWithoutDefaultRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(2);
    }
}
