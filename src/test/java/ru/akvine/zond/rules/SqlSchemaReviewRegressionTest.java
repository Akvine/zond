package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.EntityColumnMismatchRule;
import ru.akvine.zond.rules.logical.ForeignKeySetNullConflictRule;
import ru.akvine.zond.rules.logical.SqlTableWithoutPrimaryKeyRule;
import ru.akvine.zond.rules.performance.QueryWithoutIndexRule;
import ru.akvine.zond.rules.performance.SqlForeignKeyWithoutIndexRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class SqlSchemaReviewRegressionTest {
    private static final String CARD_TAG = """
            CREATE TABLE card (id bigint primary key);
            CREATE TABLE tag (id bigint primary key);
            CREATE TABLE card_tag (
                card_id bigint not null references card(id),
                tag_id bigint not null references tag(id),
                primary key (card_id, tag_id)
            );
            """;
    private static final String H2 = "spring.datasource.url=jdbc:h2:mem:cards";

    @TempDir
    public Path directory;

    @Test
    public void recognizesSingleRowSourcesByDefinitionAndDataRegardlessOfTableName() {
        ProjectFixture project = new ProjectFixture(directory).write("db/migration/V1__init.sql", """
                CREATE TABLE XDUAL (DUMMY VARCHAR2(1));
                INSERT INTO XDUAL (DUMMY) VALUES ('X');
                create table helpers.constant_row (dummy varchar(1));
                -- Служебная строка
                insert into helpers.constant_row (dummy)
                values ('X');
                create table flags (flag char(1));
                insert into flags (flag) values ('X');
                create table jobs (uuid varchar(36) not null, created_at timestamp not null);
                """);
        assertThat(project.lines(new SqlTableWithoutPrimaryKeyRule()))
                .containsExactly("V1__init.sql:7", "V1__init.sql:9");
    }

    @Test
    public void stillChecksMissingSeedsAdditionalColumnsAndMultipleRows() {
        ProjectFixture project = new ProjectFixture(directory).write("schema.sql", """
                create table xdual (dummy char(1));
                create table options (dummy varchar(1), name varchar(100));
                insert into options (dummy) values ('X');
                create table codes (dummy char(1));
                insert into codes values ('X'), ('Y');
                create table statuses (dummy char(1));
                insert into statuses (dummy) values ('A');
                """);
        assertThat(project.lines(new SqlTableWithoutPrimaryKeyRule()))
                .containsExactly("schema.sql:1", "schema.sql:2", "schema.sql:4", "schema.sql:6");
    }

    @Test
    public void laterWritesRevokeTheSingleRowAssumption() {
        ProjectFixture project = new ProjectFixture(directory)
                .write("db/migration/V1__init.sql", """
                        create table helper (dummy char(1));
                        insert into helper values ('X');
                        """);
        SqlTableWithoutPrimaryKeyRule rule = new SqlTableWithoutPrimaryKeyRule();
        assertThat(project.check(rule)).isEmpty();
        project.write("db/migration/V2__data.sql", "insert into HELPER select code from options;");
        assertThat(project.check(rule)).extracting(Violation::message).singleElement().asString().contains("'helper'");
    }

    @Test
    public void reliesOnImplicitForeignKeyIndexesOnlyForAnUnambiguousH2Datasource() {
        ProjectFixture project = new ProjectFixture(directory).write("schema.sql", CARD_TAG);
        SqlForeignKeyWithoutIndexRule rule = new SqlForeignKeyWithoutIndexRule();
        project.write("application-test.properties", H2);
        assertThat(project.check(rule)).extracting(Violation::message).singleElement().asString().contains("card_tag.tag_id");
        project.write("application.properties", H2);
        assertThat(project.check(rule)).isEmpty();
        project.write("application-prod.properties", "spring.datasource.url=jdbc:postgresql://localhost/cards");
        assertThat(project.check(rule)).extracting(Violation::message).singleElement().asString().contains("card_tag.tag_id");
    }

    @Test
    public void doesNotInferTheMigrationDialectFromOneOfSeveralConnections() {
        ProjectFixture project = new ProjectFixture(directory).write("schema.sql", CARD_TAG)
                .write("application.properties", H2 + "\nanalytics.url=jdbc:oracle:thin:@localhost:1521:orcl");
        assertThat(project.check(new SqlForeignKeyWithoutIndexRule()))
                .extracting(Violation::message).singleElement().asString().contains("card_tag.tag_id");
    }

    @Test
    public void usesTheActualIndexPrefixRatherThanTheIndexName() {
        ProjectFixture project = new ProjectFixture(directory)
                .write("db/migration/V1__init.sql", CARD_TAG + "create index ix_tag_id on card_tag(card_id, tag_id);");
        SqlForeignKeyWithoutIndexRule rule = new SqlForeignKeyWithoutIndexRule();
        assertThat(project.check(rule)).extracting(Violation::message).singleElement().asString().contains("card_tag.tag_id");
        project.write("db/migration/V2__index.sql", "create index ix_reverse on card_tag(tag_id, card_id);");
        assertThat(project.check(rule)).isEmpty();
    }

    @Test
    public void defaultsAndSetNullDoNotEnforceMandatoryJpaFields() {
        ProjectFixture project = new ProjectFixture(directory)
                .source("Task.java", """
                        @Entity @Table(name = "tasks")
                        public class Task {
                            @Id private Long id;
                            @Column(nullable = false) private boolean selected;
                            @ManyToOne @JoinColumn(name = "plan_id", nullable = false) private Plan plan;
                            @Column(nullable = false) private boolean active;
                        }
                        """)
                .write("db/migration/V1__init.sql", """
                        create table plans (id bigint primary key);
                        create table tasks (id bigint primary key, selected boolean default true,
                            plan_id bigint references plans(id) on delete set null, active boolean default false not null);
                        """);
        EntityColumnMismatchRule rule = new EntityColumnMismatchRule();
        assertThat(project.check(rule)).extracting(Violation::line).containsExactly(4, 5);
        project.write("db/migration/V2__constraint.sql", "alter table tasks alter column selected set not null;");
        assertThat(project.check(rule)).extracting(Violation::message).singleElement().asString().contains("tasks.plan_id");
    }

    @Test
    public void checksTheExactBankFilterEvenWhenTheNameComparisonIgnoresCase() {
        ProjectFixture project = new ProjectFixture(directory)
                .source("Limit.java", """
                        @Entity @Table(name = "limits")
                        public class Limit {
                            @Id private Long id;
                            @Column(name = "bank_id") private String bankId;
                            @Column(name = "bank_name") private String bankName;
                        }
                        """)
                .source("LimitRepository.java", """
                        public interface LimitRepository extends JpaRepository<Limit, Long> {
                            public Optional<Limit> findByBankIdAndBankNameIgnoreCase(String bankId, String name);
                        }
                        """)
                .write("db/migration/V1__init.sql", """
                        create table limits (id bigint primary key, bank_name varchar(100));
                        create index ix_name on limits(bank_name);
                        alter table limits add bank_id varchar(100) not null;
                        """);
        QueryWithoutIndexRule rule = new QueryWithoutIndexRule();
        assertThat(project.check(rule)).extracting(Violation::message).singleElement().asString().contains("bank_id");
        project.write("db/migration/V2__index.sql", "create index ix_bank on limits(bank_id, bank_name);");
        assertThat(project.check(rule)).isEmpty();
    }

    @Test
    public void verifiesInlineAndSeparateSetNullConstraintsWithoutReadingCommentsOrLiterals() {
        ProjectFixture project = new ProjectFixture(directory).write("schema.sql", """
                create table connections (id bigint primary key);
                create table plans (
                    connection_id bigint not null,
                    owner_id bigint references connections(id) on delete set null,
                    required_id bigint not null references connections(id) on update set null,
                    backup_id bigint not null references connections(id) on delete cascade,
                    note varchar(80) not null default 'references plans(id) on delete set null',
                    constraint fk_plan foreign key (connection_id) references connections(id)
                        on delete set null
                );
                -- alter table plans add foreign key (backup_id) references connections(id) on delete set null;
                """);
        assertThat(project.check(new ForeignKeySetNullConflictRule())).extracting(Violation::message)
                .satisfiesExactly(
                        message -> assertThat(message).contains("plans.required_id", "ON UPDATE SET NULL"),
                        message -> assertThat(message).contains("plans.connection_id", "ON DELETE SET NULL"));
    }

    @Test
    public void limitsSetNullToTheListedColumnsOfACompositeReference() {
        ProjectFixture project = new ProjectFixture(directory).write("schema.sql", """
                create table teams (tenant_id int, id int, primary key (tenant_id, id));
                create table members (tenant_id int not null, team_id int);
                alter table members add constraint fk_team foreign key (tenant_id, team_id)
                    references teams(tenant_id, id) on delete set null (team_id);
                create table roles (tenant_id int not null, team_id int,
                    foreign key (tenant_id, team_id) references teams(tenant_id, id) on delete set null);
                create table tags (tenant_id int not null, team_id int,
                    foreign key (tenant_id, team_id) references teams(tenant_id, id) on delete set null (tenant_id));
                """);
        assertThat(project.check(new ForeignKeySetNullConflictRule())).extracting(Violation::message)
                .satisfiesExactly(
                        message -> assertThat(message).contains("roles.tenant_id"),
                        message -> assertThat(message).contains("tags.tenant_id"));
    }

    @Test
    public void tracksChangedNullabilityReplacedKeysAndRenamedColumnsAcrossMigrations() {
        ProjectFixture project = new ProjectFixture(directory)
                .write("db/migration/V1__init.sql", """
                        create table parents (id bigint primary key);
                        create table children (a bigint not null, b bigint, c bigint not null, d bigint not null,
                            constraint fk_a foreign key(a) references parents(id) on delete set null,
                            constraint fk_b foreign key(b) references parents(id) on update set null,
                            constraint fk_c foreign key(c) references parents(id) on delete set null,
                            constraint fk_d foreign key(d) references parents(id) on delete set null);
                        """)
                .write("db/migration/V2__change.sql", """
                        alter table children alter column a drop not null;
                        alter table children alter column b set not null;
                        alter table children drop constraint fk_c;
                        alter table children add constraint fk_c foreign key(c) references parents(id) on delete cascade;
                        alter table children drop column d;
                        alter table children add d bigint not null;
                        alter table children rename column b to parent_id;
                        """);
        ForeignKeySetNullConflictRule rule = new ForeignKeySetNullConflictRule();
        assertThat(project.check(rule)).extracting(Violation::message).singleElement().asString()
                .contains("children.parent_id", "ON UPDATE SET NULL");
        project.write("db/migration/V3__fix.sql", "alter table children modify parent_id null;");
        assertThat(project.check(rule)).isEmpty();
    }

    @Test
    public void skipsUnresolvedReferencesAndDoesNotJoinDifferentSchemas() {
        ProjectFixture project = new ProjectFixture(directory).write("schema.sql", """
                create table a.tasks (plan_id int not null);
                alter table b.tasks add foreign key (plan_id) references plans(id) on delete set null;
                create table staged as select * from a.tasks;
                alter table staged add foreign key (plan_id) references plans(id) on delete set null;
                alter table unknown_table add foreign key (plan_id) references plans(id) on delete set null;
                create table old_tasks (plan_id int not null references plans(id) on delete set null);
                drop table old_tasks;
                create table active_tasks (plan_id int check (plan_id is not null or 1 = 1)
                    references plans(id) on delete set null);
                """);
        assertThat(project.check(new ForeignKeySetNullConflictRule())).isEmpty();
    }

    @Test
    public void keepsLiquibaseReferentialActionsAndHonorsLaterNullabilityChanges() {
        ProjectFixture project = new ProjectFixture(directory).write("db/changelog.xml", """
                <databaseChangeLog><changeSet id="one" author="admin">
                  <createTable tableName="tasks">
                    <column name="plan_id" type="BIGINT"><constraints nullable="false"/></column>
                    <column name="creator_id" type="BIGINT"><constraints nullable="false"/></column>
                  </createTable>
                  <addForeignKeyConstraint baseTableName="tasks" baseColumnNames="plan_id" constraintName="fk_plan"
                    referencedTableName="plans" referencedColumnNames="id" onDelete="SET NULL"/>
                  <addForeignKeyConstraint baseTableName="tasks" baseColumnNames="creator_id" constraintName="fk_user"
                    referencedTableName="users" referencedColumnNames="id" onUpdate="SET NULL" onDelete="CASCADE"/>
                  <dropNotNullConstraint tableName="tasks" columnName="plan_id"/>
                </changeSet></databaseChangeLog>
                """);
        assertThat(project.check(new ForeignKeySetNullConflictRule())).extracting(Violation::message)
                .singleElement().asString().contains("tasks.creator_id", "ON UPDATE SET NULL");
    }

    @Test
    public void honorsOracleGroupedModifyAndNamedNotNullConstraintRemoval() {
        ProjectFixture project = new ProjectFixture(directory).write("schema.sql", """
                create table orders (
                    shop_id number(22,0) not null references shops(id) on delete set null,
                    desk_id number(22,0) references desks(id) on delete set null,
                    org_id number(22,0) constraint nn_org not null references orgs(id) on delete set null
                );
                alter table orders modify (shop_id null, desk_id number(22,0) not null);
                alter table orders drop constraint nn_org;
                """);
        assertThat(project.check(new ForeignKeySetNullConflictRule())).extracting(Violation::message)
                .singleElement().asString().contains("orders.desk_id");
    }
}
