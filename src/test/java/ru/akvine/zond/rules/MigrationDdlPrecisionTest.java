package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.logical.DuplicateFlywayVersionRule;
import ru.akvine.zond.rules.logical.InvalidTableDefinitionRule;
import ru.akvine.zond.rules.logical.LiquibaseDuplicateChangeSetRule;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.logical.SqlNotNullWithoutDefaultRule;
import ru.akvine.zond.rules.performance.SqlForeignKeyWithoutIndexRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class MigrationDdlPrecisionTest {
    @TempDir
    public Path directory;

    @Test
    public void honorsNestedIncludeAllOrderWhenDroppingTablesAndForeignKeys() {
        String root = "src/main/resources/db/";
        ProjectFixture project = new ProjectFixture(directory)
                .write(root + "changelog.xml", """
                        <databaseChangeLog><include file="db/v1/main.xml"/></databaseChangeLog>
                        """)
                .write(root + "v1/main.xml", """
                        <databaseChangeLog>
                          <includeAll path="db/v1/loaders"/>
                          <includeAll path="db/v1/features"/>
                        </databaseChangeLog>
                        """)
                .write(root + "v1/loaders/001-create.xml", """
                        <databaseChangeLog><changeSet id="one" author="admin">
                          <createTable tableName="links">
                            <column name="user_id" type="BIGINT"/>
                          </createTable>
                          <addForeignKeyConstraint baseTableName="links" baseColumnNames="user_id"
                            constraintName="fk_link" referencedTableName="users" referencedColumnNames="id"/>
                          <createTable tableName="orders">
                            <column name="user_id" type="BIGINT">
                              <constraints references="users(id)" foreignKeyName="fk_order"/>
                            </column>
                            <column name="client_id" type="BIGINT"><constraints references="clients(id)"/></column>
                          </createTable>
                        </changeSet></databaseChangeLog>
                        """)
                .write(root + "v1/features/2025/001-cleanup.xml", """
                        <databaseChangeLog><changeSet id="two" author="admin">
                          <dropTable tableName="LINKS"/>
                          <dropForeignKeyConstraint baseTableName="orders" constraintName="FK_ORDER"/>
                        </changeSet></databaseChangeLog>
                        """);
        ScanContext context = project.context();
        assertThat(DbSchema.of(context).find("links")).isEmpty();
        assertThat(new SqlForeignKeyWithoutIndexRule().checkContext(context)).extracting(Violation::message)
                .singleElement().asString().contains("orders.client_id");
    }

    @Test
    public void relativeYamlIncludesAndCircularReferencesDoNotLoseOrRepeatFiles() {
        ProjectFixture project = new ProjectFixture(directory)
                .write("db/main.yaml", """
                        databaseChangeLog:
                          - include:
                              file: parts/z-init.sql
                              relativeToChangelogFile: true
                          - include:
                              file: parts/a-drop.sql
                              relativeToChangelogFile: true
                          - include:
                              file: main.yaml
                              relativeToChangelogFile: true
                        """)
                .write("db/parts/z-init.sql", "create table invoice (id int);")
                .write("db/parts/a-drop.sql", "drop table invoice;");
        ScanContext context = project.context();
        assertThat(DbSchema.migrations(context)).extracting(TextFile::name)
                .containsExactly("main.yaml", "z-init.sql", "a-drop.sql");
        assertThat(DbSchema.of(context).find("invoice")).isEmpty();
    }

    @Test
    public void excludesDroppedForeignKeysAndDetectsDroppedIndexesAcrossVersions() {
        ProjectFixture project = new ProjectFixture(directory)
                .write("db/migration/V1__init.sql", """
                        create table orders (
                            id bigint primary key,
                            client_id int references clients(id),
                            parent_id int references parents(id),
                            owner_id int,
                            constraint fk_owner foreign key (owner_id) references owner(id)
                        );
                        create index ix_client on orders (client_id);
                        """)
                .write("db/migration/V2__cleanup.sql", """
                        alter table orders drop constraint fk_owner, drop column parent_id;
                        alter table orders rename column client_id to customer_id;
                        drop index ix_client;
                        """);
        assertThat(project.check(new SqlForeignKeyWithoutIndexRule())).extracting(Violation::message)
                .singleElement().asString().contains("orders.customer_id");
    }

    @Test
    public void checksNamesOnBothSidesOfDeclarationsAndRejectsDuplicatePrimaryKeys() {
        List<Violation> findings = new ProjectFixture(directory).write("V1__bad.sql", """
                create table orders (id int, ID bigint);
                create table items (id int primary key, primary key (id));
                create table bills (amount decimal(10,2), constraint pk primary key (bill_id));
                create table users (id bigint, unique(id, id));
                create table payments (id bigint, constraint fk foreign key (client) references clients(id));
                create table tags (name text, constraint u unique (name), constraint u check (name <> ''));
                create table products (id bigint, index idx (code));
                """).check(new InvalidTableDefinitionRule());
        assertThat(findings).extracting(Violation::line).containsExactly(1, 2, 3, 4, 5, 6, 7);
        assertThat(findings.get(2).message()).contains("bill_id");
        assertThat(findings.get(4).message()).contains("client");
    }

    @Test
    public void verifiesIndexAndForeignKeyNamesAgainstTheSchemaAtThatPoint() {
        ProjectFixture project = new ProjectFixture(directory).write("V1__init.sql", """
                create table users (id bigint primary key, email varchar(80));
                create index ix_email on users (email);
                alter table users rename column email to address;
                create index ix_bad on users (email);
                alter table users add constraint uq unique (adress);
                create table orders (user_id bigint, foreign key (user_id) references users (user_id));
                alter table orders add constraint fk foreign key (client_id) references users (id);
                create index lower_ix on users (lower(address));
                create index external_ix on external (id);
                alter table users add column email varchar(100);
                create index ix_new on users (email);
                create index ix_spelling on orders (userid);
                """);
        assertThat(project.check(new InvalidTableDefinitionRule())).extracting(Violation::line)
                .containsExactly(4, 5, 6, 7, 12);
    }

    @Test
    public void refusesToAssumeConditionalOrUnrelatedDefinitionsDescribeTheIndex() {
        ProjectFixture project = new ProjectFixture(directory).write("V1__init.sql", """
                create table if not exists orders (id int);
                create index ix_orders on orders (code);
                create table users (id int);
                create index ix_other on archives.users (email);
                """).write("other.sql", "create index ix on users (owner);")
                .write("db/changelog/changelog.sql", """
                        --liquibase formatted sql
                        --changeset team:1 dbms:postgresql
                        create table orders (id int);
                        --changeset team:2 dbms:mysql
                        create index ix on orders (client_id);
                        """);
        assertThat(project.check(new InvalidTableDefinitionRule())).isEmpty();
    }

    @Test
    public void checksForeignKeyArityWithoutAssumingThatTheReferencedTableIsInTheProject() {
        List<String> findings = new ProjectFixture(directory).write("keys.sql", """
                create table child (a int, b int, foreign key (a, b) references owner (id));
                alter table clients add constraint fk foreign key (name) references crm.users(first, last);
                alter table child add foreign key (a, b) references parent;
                alter table child add foreign key (a, b) references parent (x, y);
                """).lines(new InvalidTableDefinitionRule());
        assertThat(findings).containsExactly("keys.sql:1", "keys.sql:2");
    }

    @Test
    public void avoidsGuessingNamesFromExpressionsAndInheritedColumns() {
        assertThat(new ProjectFixture(directory).write("V1__ok.sql", """
                create table mixed ("Id" int, "ID" int, primary key ("Id", "ID"));
                create table tags (constraint pk primary key (name), name varchar(80), index ix (lower(name)));
                create table rates (like prices including defaults, primary key (id));
                create table child (info text, unique (name)) inherits (parent);
                create table copy as select * from original;
                create table t (key varchar(8), value text, unique (key));
                """).lines(new InvalidTableDefinitionRule())).isEmpty();
    }

    @Test
    public void skipsSqlInsideCommentsLiteralsAndDollarQuotedBodies() {
        ProjectFixture project = new ProjectFixture(directory).write("script.sql", """
                /* outer /* nested */ DROP TABLE hidden; */
                do $work$
                begin
                  perform 1; DROP TABLE hidden;
                end;
                $work$;
                select 'it''s a ; DROP TABLE hidden;';
                select "a; DROP TABLE hidden; --";
                create/* table */table data(id int, label text default '), id int, primary key', code int);
                drop table obsolete;
                """);
        ScanContext context = project.context();
        assertThat(SqlStatements.of(context.textFiles().getFirst())).extracting(SqlStatements.Statement::line)
                .containsExactly(2, 7, 8, 9, 10);
        assertThat(new SqlDestructiveStatementRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(10);
        DbSchema.Table data = DbSchema.of(context).find("data").orElseThrow();
        assertThat(data.columns()).extracting(DbSchema.Column::name).containsExactly("id", "label", "code");
        assertThat(data.hasPrimaryKey()).isFalse();
        assertThat(new InvalidTableDefinitionRule().checkContext(context)).isEmpty();
    }

    @Test
    public void preservesSeparatorsInQuotedNamesAndReportsTheFollowingCommand() {
        List<SqlStatements.Statement> statements = SqlStatements.parse(List.of(
                "\uFEFFCREATE TABLE \"d;--a\" (\"a,b\" int, \"b)\" text, [weird;--] int);",
                "GO", "DROP TABLE users; DROP TABLE archived;"));
        assertThat(statements).extracting(SqlStatements.Statement::line).containsExactly(1, 3, 3);
        assertThat(DbSchema.changes(statements.getFirst().text()).getFirst().columns())
                .extracting(DbSchema.Column::name).containsExactly("a,b", "b)", "weird;--");
    }

    @Test
    public void treatsDefaultAndMandatoryStatusPerColumnInMultiActionAlter() {
        ProjectFixture project = new ProjectFixture(directory).write("changes.sql", """
                alter table client add name text default 'x,y' not null, add team_id int not null;
                alter table client add (price decimal(10, 2) not null, label text default 'not null');
                alter table client add codes int default (null) not null;
                alter table client add id bigint generated always as identity not null;
                alter table client add text_value varchar(80) default 'null' not null;
                alter table client add optional varchar(80) comment 'not null';
                alter table client add external_id int check (external_id is not null or team_id is null);
                """);
        List<Violation> issues = project.check(new SqlNotNullWithoutDefaultRule());
        assertThat(issues).extracting(Violation::line).containsExactly(1, 2, 3);
        assertThat(issues.getFirst().message()).contains("team_id");
        assertThat(issues.get(1).message()).contains("price");
    }

    @Test
    public void supportsGroupedAddAndMultipleRenameActionsWhenRebuildingSchema() {
        ScanContext context = new ProjectFixture(directory).write("schema.sql", """
                create table clients (id int primary key);
                alter table clients add (cost numeric(10, 2), name varchar(32));
                alter table clients rename column name to title, add region text default 'a,b';
                """).context();
        DbSchema.Table clients = DbSchema.of(context).find("clients").orElseThrow();
        assertThat(clients.columns()).extracting(DbSchema.Column::name).containsExactly("id", "cost", "title", "region");
        assertThat(clients.find("title").orElseThrow().length()).isEqualTo(32);
    }

    @Test
    public void comparesNumericFlywayPartsAndAppliesRepeatablesAfterVersionedScripts() {
        ScanContext context = new ProjectFixture(directory)
                .write("db/migration/V1.2__rename.sql", "alter table orders rename column code to ref;")
                .write("db/migration/V1__init.sql", "create table orders (id int, initial text);")
                .write("db/migration/V1.0.1__change.sql", "alter table orders rename column initial to code;")
                .write("db/migration/R__repeat.sql", "alter table orders rename column ref to final_code;")
                .write("db/migration/U1__undo.sql", "drop table orders;")
                .context();
        assertThat(DbSchema.migrations(context)).extracting(TextFile::name)
                .containsExactly("V1__init.sql", "V1.0.1__change.sql", "V1.2__rename.sql", "R__repeat.sql");
        assertThat(DbSchema.of(context).find("orders").orElseThrow().find("final_code")).isPresent();
    }

    @Test
    public void detectsEquivalentFlywayVersionsOnlyWithinOneMigrationDirectory() {
        ProjectFixture project = new ProjectFixture(directory)
                .write("shop/db/migration/V1_2__a.sql", "")
                .write("shop/db/migration/V01.002.0__b.sql", "")
                .write("shop/db/migration/V1.20__different.sql", "")
                .write("shop/db/migration/V2__postgres.sql", "")
                .write("shop/db/migration/V2__mysql.sql", "")
                .write("shop/db/migration/R__repeat.sql", "")
                .write("shop/db/migration/U1_2__undo.sql", "")
                .write("shop/db/migration/test/V1__a.sql", "")
                .write("shop/db/migration/test/V1__b.sql", "")
                .write("billing/db/migration/V1_2__c.sql", "");
        List<Violation> issues = project.check(new DuplicateFlywayVersionRule());
        assertThat(issues).hasSize(1);
        assertThat(issues.getFirst().message()).contains("1.2");
    }

    @Test
    public void formattedSqlDistinguishesLiquibaseContextsAndFakeDirectivesInDollarQuotes() {
        ProjectFixture project = new ProjectFixture(directory).write("db/changelog/history.sql", """
                --liquibase formatted sql
                --changeset team:1 dbms:postgresql
                do $fn$
                --changeset team:1
                begin perform 1; end;
                $fn$;
                --changeset team:1 dbms:mysql
                select 2;
                --changeset team:1 dbms:postgresql
                select 3;
                """).write("db/helpers.sql", "--changeset a:1\n--changeset a:1");
        assertThat(project.lines(new LiquibaseDuplicateChangeSetRule())).containsExactly("history.sql:9");
    }

    @Test
    public void liquibaseCompositeKeyIsOneKeyAndDuplicateColumnsAreStillReported() {
        ScanContext context = new ProjectFixture(directory).write("db/history.xml", """
                <databaseChangeLog>
                  <changeSet id="one" author="team">
                    <createTable tableName="links">
                      <column name="user_id" type="BIGINT"><constraints primaryKey="true"/></column>
                      <column name="role_id" type="BIGINT"><constraints primaryKey="true"/></column>
                    </createTable>
                    <createTable tableName="broken">
                      <column name="user_id" type="BIGINT"/>
                      <column name="user_id" type="BIGINT"/>
                    </createTable>
                  </changeSet>
                </databaseChangeLog>
                """).context();
        assertThat(new InvalidTableDefinitionRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(7);
        DbSchema.Table links = DbSchema.of(context).find("links").orElseThrow();
        assertThat(links.isUnique(List.of("user_id"))).isFalse();
        assertThat(links.isUnique(List.of("user_id", "role_id"))).isTrue();
    }

    @Test
    public void liquibaseYamlDetectsMismatchedForeignKeyAndSkipsRollback() {
        assertThat(new ProjectFixture(directory).write("db/history.yaml", """
                databaseChangeLog:
                  - changeSet:
                      id: two
                      author: team
                      changes:
                        - addForeignKeyConstraint:
                            baseTableName: prices
                            baseColumnNames: shop_id,sku
                            referencedTableName: shops
                            referencedColumnNames: id
                      rollback:
                        - sql: CREATE TABLE broken (a int, a int)
                """).check(new InvalidTableDefinitionRule())).hasSize(1);
    }
}
