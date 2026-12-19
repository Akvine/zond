package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ForeignKeySetNullConflictRule;
import ru.akvine.zond.rules.logical.SqlTableWithoutPrimaryKeyRule;
import ru.akvine.zond.rules.performance.QueryWithoutIndexRule;
import ru.akvine.zond.rules.performance.SqlForeignKeyWithoutIndexRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class IndexUsageContextPrecisionTest {
    private static final String PARENT = "create table owner(id bigint primary key);\n";
    private static final String TASKS = PARENT + """
            create table tasks(id bigint primary key, owner_id bigint references owner(id), tag varchar(64));
            """;
    private static final String LOOKUP = """
            @Entity @Table(name="tasks")
            class Task {
                @Id Long id;
                @Column(name="owner_id") Long ownerId;
                String tag;
            }
            interface Repo extends JpaRepository<Task, Long> {
                Task findByOwnerIdAndTagIgnoreCase(Long ownerId, String tag);
            }
            """;

    @TempDir
    public Path directory;

    public ProjectFixture database(String ddl) {
        return new ProjectFixture(directory).write("db/migration/V1__schema.sql", ddl);
    }

    @Test
    public void aMissingIndexIsNotEvidenceThatTheApplicationSearchesByThatKey() {
        ProjectFixture project = database(TASKS).source("Dao.java", """
                class Dao {
                    void run(JdbcTemplate jdbc) {
                        jdbc.queryForList("select t.owner_id from tasks t where t.id=? /* t.owner_id=? */", 1);
                        jdbc.queryForList("select t.id from others t where t.owner_id=?", 1);
                    }
                }
                """);
        assertThat(project.check(new SqlForeignKeyWithoutIndexRule())).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("tasks.owner_id").doesNotContain("Dao.java");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
    }

    @Test
    public void matchingNativeFilterStrengthensTheFindingAndGivesItsLocation() {
        ProjectFixture project = database(TASKS).source("Dao.java", """
                class Dao {
                    void run(JdbcTemplate jdbc) {
                        jdbc.queryForList("select t.id from tasks t where t.owner_id=?", 1);
                    }
                }
                """);
        assertThat(project.check(new SqlForeignKeyWithoutIndexRule())).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("tasks.owner_id", "Dao.java:3");
            assertThat(issue.confidence()).isEqualTo(Confidence.PROBABLE);
        });
    }

    @Test
    public void resolvesJoinColumnFromMappedSuperclassAndRenamedJpaEntity() {
        ProjectFixture project = database(TASKS).source("Repo.java", """
                @MappedSuperclass class Base {
                    @ManyToOne @JoinColumn(name="owner_id") Owner account;
                }
                @Entity(name="Job") @Table(name="tasks") class Task extends Base { @Id Long id; }
                interface Repo extends JpaRepository<Task, Long> {
                    @Query("select j from Job j where j.account.id=:id") List<Task> byOwner(Long id);
                }
                """);
        assertThat(project.check(new SqlForeignKeyWithoutIndexRule())).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("tasks.owner_id", "Repo.java:6");
            assertThat(issue.confidence()).isEqualTo(Confidence.PROBABLE);
        });
    }

    @Test
    public void cascadesAreEvidenceEvenWithoutJavaSources() {
        ProjectFixture project = database(PARENT + """
                create table tasks(id bigint primary key, account bigint references owner(id) on delete cascade);
                """);
        assertThat(project.check(new SqlForeignKeyWithoutIndexRule())).singleElement().satisfies(issue -> {
            assertThat(issue.confidence()).isEqualTo(Confidence.PROBABLE);
            assertThat(issue.message()).contains("ON DELETE CASCADE");
        });
    }

    @Test
    public void compositeFkSupportsReverseIndexOrderAndRechecksAfterDrop() {
        ProjectFixture project = database("""
                create table accounts(org int, id int, primary key(org, id));
                create table tasks(id int primary key, tenant int, owner_id int,
                    constraint fk_account foreign key (tenant, owner_id) references accounts(org,id));
                create index ix_tasks on tasks(owner_id, tenant);
                alter table tasks rename column owner_id to account_id;
                """);
        SqlForeignKeyWithoutIndexRule rule = new SqlForeignKeyWithoutIndexRule();
        assertThat(project.check(rule)).isEmpty();
        project.write("db/migration/V2__removed.sql", "drop index ix_tasks;");
        assertThat(project.check(rule)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("tasks.tenant", "tasks.account_id"));
        project.write("db/migration/V3__removed.sql", "alter table tasks drop constraint fk_account;");
        assertThat(project.check(rule)).isEmpty();
    }

    @Test
    public void appliesTheImplicitInnoDbIndexOnlyToItsTableAndTracksRenames() {
        ProjectFixture project = database(PARENT + """
                create table tasks(id bigint primary key, account bigint,
                    foreign key(account) references owner(id)) engine=InnoDB;
                alter table tasks rename to jobs;
                alter table jobs add column billing bigint references owner(id);
                create table remarks(id bigint primary key, creator bigint references owner(id));
                """);
        assertThat(project.check(new SqlForeignKeyWithoutIndexRule())).extracting(Violation::message)
                .singleElement().asString().contains("remarks.creator");
    }

    @Test
    public void aFunctionOfTheForeignKeyDoesNotCoverThePlainColumn() {
        ProjectFixture project = database(TASKS + "create index ix on tasks(abs(owner_id));");
        SqlForeignKeyWithoutIndexRule rule = new SqlForeignKeyWithoutIndexRule();
        assertThat(project.check(rule)).hasSize(1);
        project.write("db/migration/V2__exact.sql", "create index ix_exact on tasks(owner_id desc);");
        assertThat(project.check(rule)).isEmpty();
    }

    @Test
    public void ignoreCaseLookupCanUseUpperIndexUntilDropped() {
        ProjectFixture project = database(TASKS + "create index ix_upper on tasks(upper(tag), owner_id);")
                .source("Repo.java", LOOKUP);
        QueryWithoutIndexRule rule = new QueryWithoutIndexRule();
        assertThat(project.check(rule)).isEmpty();
        project.write("db/migration/V2__remove.sql", "drop index ix_upper;");
        assertThat(project.check(rule)).extracting(Violation::message).singleElement().asString()
                .contains("owner_id").doesNotContain("просматривает таблицу целиком");
    }

    @Test
    public void ignoreCaseUpperIndexMustLeadOnTheCorrectTableAndBeUnconditional() {
        ProjectFixture project = database(TASKS + """
                create table events(id bigint, tag varchar(64));
                create index ix_events on events(upper(tag));
                create index ix_partial on tasks(upper(tag)) where id > 0;
                create index ix_other on tasks(id, upper(tag));
                """).source("Repo.java", LOOKUP);
        assertThat(project.check(new QueryWithoutIndexRule())).hasSize(1);
    }

    @Test
    public void anApplicationInsertInvalidatesTheAssumptionOfASingleConstantRow() {
        ProjectFixture project = database("""
                create table one_row(dummy varchar(1));
                insert into one_row(dummy) values('X');
                """).source("Read.java", """
                class Read { void read(JdbcTemplate jdbc) { jdbc.queryForList("select dummy from one_row"); } }
                """);
        SqlTableWithoutPrimaryKeyRule rule = new SqlTableWithoutPrimaryKeyRule();
        assertThat(project.check(rule)).isEmpty();
        project.source("Write.java", """
                class Write { void append(JdbcTemplate jdbc) { jdbc.update("insert into one_row(dummy) values(?)", "X"); } }
                """);
        assertThat(project.check(rule)).extracting(Violation::message).singleElement().asString().contains("one_row");
    }

    @Test
    public void defaultNullDoesNotMakeAMandatoryColumnNullable() {
        ProjectFixture project = database(PARENT + """
                create table tasks(id bigint primary key, account bigint not null references owner(id) on delete set null);
                alter table tasks alter column account set default null;
                """);
        ForeignKeySetNullConflictRule rule = new ForeignKeySetNullConflictRule();
        assertThat(project.check(rule)).hasSize(1);
        project.write("db/migration/V2__relax.sql", "alter table tasks alter column account drop not null;");
        assertThat(project.check(rule)).isEmpty();
    }

    @Test
    public void preservesConstraintThroughRenameWithoutMistakingANewTableForTheOldOne() {
        ProjectFixture project = database(PARENT + """
                create table tasks(id bigint primary key, account bigint not null,
                     constraint fk_account foreign key(account) references owner(id) on delete set null);
                alter table tasks rename to archived;
                create table tasks(id bigint primary key, account bigint);
                """);
        ForeignKeySetNullConflictRule rule = new ForeignKeySetNullConflictRule();
        assertThat(project.check(rule)).extracting(Violation::message).singleElement().asString()
                .contains("archived.account");
        project.write("db/migration/V2__remove.sql", "alter table archived drop constraint fk_account;");
        assertThat(project.check(rule)).isEmpty();
    }

    @Test
    public void expressionsAfterTheFirstColumnPreserveIndexCoverage() {
        ProjectFixture project = database(TASKS + "create index ix on tasks(owner_id, lower(tag));");
        SqlForeignKeyWithoutIndexRule rule = new SqlForeignKeyWithoutIndexRule();
        assertThat(project.check(rule)).isEmpty();
    }

    @Test
    public void droppingAnotherIndexedColumnInvalidatesTheEntireIndex() {
        ProjectFixture project = database(TASKS + """
                create index ix on tasks(owner_id, tag);
                alter table tasks drop column tag;
                """);
        assertThat(project.check(new SqlForeignKeyWithoutIndexRule())).extracting(Violation::message)
                .singleElement().asString().contains("tasks.owner_id");
    }

    @Test
    public void anEmbeddedIdFilterAlsoUsingThePrimaryKeyPrefixIsWeakerEvidence() {
        ProjectFixture project = database(PARENT + """
                create table stats(day_no int, account_id bigint references owner(id), primary key(day_no, account_id));
                """).source("Repo.java", """
                @Embeddable class StatsId {
                    @Column(name="day_no") int day;
                    @Column(name="account_id") Long account;
                }
                @Entity @Table(name="stats") class Stats { @EmbeddedId StatsId id; }
                interface Repo extends JpaRepository<Stats, StatsId> {
                    @Query("from Stats s where s.id.day=:day and s.id.account=:account") Stats get(int day, Long account);
                }
                """);
        SqlForeignKeyWithoutIndexRule rule = new SqlForeignKeyWithoutIndexRule();
        assertThat(project.check(rule)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("stats.account_id", "Repo.java:7", "ведущим индексом");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
    }

    @Test
    public void prefersAQueryWithoutACompetingLeadingIndex() {
        ProjectFixture project = database(TASKS).source("Dao.java", """
                class Dao {
                    void run(JdbcTemplate jdbc) {
                        jdbc.queryForList("select id from tasks where owner_id=? and id=?", 1, 2);
                        jdbc.queryForList("select id from tasks where owner_id=?", 1);
                    }
                }
                """);
        assertThat(project.check(new SqlForeignKeyWithoutIndexRule())).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("Dao.java:4").doesNotContain("Dao.java:3");
            assertThat(issue.confidence()).isEqualTo(Confidence.PROBABLE);
        });
    }

    @Test
    public void anIndexOnOnlyTheSecondComponentDoesNotDisproveTheCompositeKeyFinding() {
        ProjectFixture project = database("""
                create table accounts(org int, id int, primary key(org, id));
                create table tasks(id int primary key, tenant int, owner_id int,
                    constraint fk_account foreign key (tenant, owner_id) references accounts(org,id));
                create index ix_tasks on tasks(owner_id, id);
                """);
        SqlForeignKeyWithoutIndexRule rule = new SqlForeignKeyWithoutIndexRule();
        assertThat(project.check(rule)).hasSize(1);
        project.write("db/migration/V2__full.sql", "create index ix_full on tasks(owner_id, tenant, id);");
        assertThat(project.check(rule)).isEmpty();
    }

    @Test
    public void partialIndexSupportsTheReferenceOnlyIfItIncludesAllNonNullValues() {
        ProjectFixture project = database(TASKS + "create index ix_tag on tasks(owner_id) where tag is not null;");
        SqlForeignKeyWithoutIndexRule rule = new SqlForeignKeyWithoutIndexRule();
        assertThat(project.check(rule)).hasSize(1);
        project.write("db/migration/V2__nonnull.sql", "create index ix_owner on tasks(owner_id) where (owner_id is not null);");
        assertThat(project.check(rule)).isEmpty();
    }
}
