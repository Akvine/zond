package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DeleteWithoutWhereRule;
import ru.akvine.zond.rules.logical.ObsoleteSqlColumnRule;
import ru.akvine.zond.rules.logical.ObsoleteSqlTableRule;
import ru.akvine.zond.rules.logical.SqlChangeWithoutWhereRule;
import ru.akvine.zond.rules.logical.SqlNullComparisonRule;
import ru.akvine.zond.rules.logical.SqlWriteShapeRule;
import ru.akvine.zond.rules.logical.UnknownSqlColumnRule;
import ru.akvine.zond.rules.logical.UpdateWithoutWhereRule;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlTokens;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class SqlStatementPrecisionTest {
    @TempDir
    public Path directory;

    public ProjectFixture database() {
        return new ProjectFixture(directory).write("db/migration/V1__schema.sql", """
                create table orders (id bigint primary key, user_id bigint, status varchar(32));
                create table users (id bigint primary key, login varchar(32));
                """);
    }

    @Test
    public void checksBothSidesOfJoinExpressionsAndCollectsEachMissingNameOnce() {
        ScanContext context = database().source("Orders.java", """
                interface Orders {
                    @Query(value = "select upper(u.bad_login), o.id from orders o " +
                            "join users u on u.id=o.bad_key where u.bad_login=:name", nativeQuery=true)
                    Object search(String name);
                    @NativeQuery("select u.login from orders o join users u on u.id=o.user_id order by u.login")
                    Object sorted();
                }
                """).context();
        assertThat(new UnknownSqlColumnRule().checkContext(context)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).containsOnlyOnce("users.bad_login").containsOnlyOnce("orders.bad_key");
            assertThat(issue.line()).isEqualTo(2);
        });
    }

    @Test
    public void checksUnqualifiedNamesInJdbcAndIgnoresJpqlAndLogMessages() {
        ScanContext context = database().source("Dao.java", """
                class Dao {
                    void run(JdbcTemplate jdbc, EntityManager em) {
                        jdbc.queryForList("select id from orders where userid = ?", 10);
                        jdbc.update("update orders set state = upper('x') where id = ?", 1);
                        jdbc.update("delete from orders where obsolete is null");
                        em.createQuery("select o.someProperty from orders o where o.abc = :key");
                        log.info("select typo from orders");
                    }
                }
                """).context();
        assertThat(new UnknownSqlColumnRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(3, 4, 5);
    }

    @Test
    public void respectsQuotedNamesProjectionAliasesCastsAndParameters() {
        ScanContext context = database().source("Dao.java", """
                class Dao {
                    void run(NamedParameterJdbcTemplate jdbc) {
                        jdbc.query("select id display_id from orders order by display_id", args, mapper);
                        jdbc.query("select id as display_id from orders order by display_id", args, mapper);
                        jdbc.query("select upper(status) label from orders order by label", args, mapper);
                        jdbc.query("select o.id from orders o where o.status = :status::text /* o.bad */", args, mapper);
                        jdbc.query("select o.\\\"missing\\\" from public.\\\"orders\\\" as o", args, mapper);
                    }
                }
                """).context();
        assertThat(new UnknownSqlColumnRule().checkContext(context)).extracting(Violation::line).containsExactly(7);
    }

    @Test
    public void usesCallSiteForQualifiedConstantsAndSkipsChangedLocalVariables() {
        ScanContext context = database().source("Dao.java", """
                interface Statements {
                    String START = "select " + "misspelled";
                }
                class Dao {
                    static final String FROM = " from users";
                    void run(EntityManager em, String filter) {
                        final String sql = Statements.START + FROM;
                        em.createNativeQuery(sql);
                        String changed = "select mistaken from orders";
                        changed = filter;
                        em.createNativeQuery(changed);
                        em.createNativeQuery(Statements.START + filter);
                    }
                }
                """).context();
        assertThat(new UnknownSqlColumnRule().checkContext(context)).extracting(Violation::line).containsExactly(8);
    }

    @Test
    public void validatesMigrationAgainstTheSchemaAtThatPointAndApplicationAgainstFinalNames() {
        ScanContext context = database().write("db/migration/V2__second.sql", """
                insert into users(id, login) values(1, 'a');
                alter table users rename column login to account_name;
                update users set login='x' where id=2;
                update users set not_added=2 where id=3;
                alter table users add not_added int;
                update users set not_added=2 where id=1;
                """).source("Repo.java", """
                interface Repo {
                    @NativeQuery("select u.login, u.missing from users u") Object read();
                    @NativeQuery("select account_name, not_added from users") Object valid();
                }
                """).context();
        List<Violation> obsolete = new ObsoleteSqlColumnRule().checkContext(context);
        assertThat(obsolete).extracting(Violation::line).containsExactlyInAnyOrder(3, 2);
        assertThat(obsolete).allSatisfy(issue -> assertThat(issue.message()).contains("users.login", "account_name"));
        assertThat(new UnknownSqlColumnRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(4, 2);
    }

    @Test
    public void doesNotInferMigrationOrderBetweenUnrelatedFilesOrSchemasFromIncompleteDdl() {
        ScanContext context = database().write("manual/backfill.sql", "update users set unknown = 1 where id=1;")
                .write("create.sql", "create table archive as select * from users;")
                .source("Repo.java", """
                        interface Repo {
                            @NativeQuery("select possibly_valid from archive") String archived();
                            @NativeQuery("select x.missing from external x join users u on x.id=u.id") String other();
                            @NativeQuery("select x.flag from (select id as flag from orders) x") int nested();
                        }
                        """).context();
        assertThat(new UnknownSqlColumnRule().checkContext(context)).isEmpty();
    }

    @Test
    public void checksOnlyStaticMybatisStatementsAndPreservesLocation() {
        ScanContext context = database().write("Orders.xml", """
                <mapper namespace="Orders">
                  <!-- <select id="gone">select removed from orders where id = null</select> -->
                  <select id="ok">select id from orders where id = #{id}</select>
                  <select id="bad">select o.miss from orders o</select>
                  <select id="dynamic">select <include refid="cols"/> from orders</select>
                  <select id="variable">select ${column} from orders</select>
                </mapper>
                """).context();
        assertThat(new UnknownSqlColumnRule().checkContext(context)).extracting(Violation::line).containsExactly(4);
        assertThat(new SqlNullComparisonRule().checkContext(context)).isEmpty();
    }

    @Test
    public void checksInsertListsWithoutNeedingSchemaAndSkipsStarsAndQuotedCaseDifferences() {
        ScanContext context = new ProjectFixture(directory).write("db/migration/V1__data.sql", """
                insert into t(a, b) values (1, concat('a,b', 'c')), (2);
                insert into t(a, b) values (1, coalesce(null, 'a,b')), (2, 'b');
                insert into t(a, A) values (1, 2);
                insert into t(a, b) select id from old_table;
                insert into t(a, b) select * from source;
                insert into t("ID", "id") values (1, 2);
                insert into t(a,b) select id, max(x) from source group by id;
                """).context();
        assertThat(new SqlWriteShapeRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(1, 3, 4);
    }

    @Test
    public void checksBatchAndPreparedInsertAndSkipsUnknownProjection() {
        ScanContext context = database().source("Dao.java", """
                class Dao {
                    void save(Connection conn, JdbcTemplate jdbc, String suffix) {
                        conn.prepareStatement("insert into orders (id, status) values (?)");
                        jdbc.batchUpdate("insert into users(id, login) values(?, upper(?))", args);
                        jdbc.update("insert into users(id, login) values(?, ?, ?)", 1, 2, 3);
                        jdbc.update("insert into users(id, login) " + suffix);
                    }
                }
                """).context();
        assertThat(new SqlWriteShapeRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(3, 5);
    }

    @Test
    public void nullComparisonsInPredicatesAreNotAssignmentsOrText() {
        ScanContext context = database().write("db/migration/V2__data.sql", """
                update orders set status = null where id = 1;
                update orders set status = 'where status = null' where id is not null;
                delete from orders where status <> NULL;
                update orders set id = (select min(id) from users where login = null);
                select id from users where exists (select 1 from orders where id=1) and login = null;
                """).source("Repo.java", """
                interface Repo {
                    @Query("select u from User u where null = u.login") User find();
                    @Query("select u from User u where u.login is null") User valid();
                    @Query("select u from User u where u.login = 'null'") User literal();
                }
                """).context();
        assertThat(new SqlNullComparisonRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(3, 4, 5, 2);
    }

    @Test
    public void onlyTopLevelWhereCanRestrictAWrite() {
        String code = """
                class Dao {
                    void change(JdbcTemplate jdbc) {
                        jdbc.update("update users set login=(select login from old where id=1)");
                        jdbc.update("update users set login='where id=1'");
                        jdbc.update("update users set login=? /* where id=1 */", login);
                        jdbc.update("update users set login=? where id in (select id from old)", login);
                        jdbc.update("delete from users -- where id=1");
                        jdbc.update("delete from users returning id");
                        jdbc.update("delete from users where login='where'");
                        jdbc.update("with chosen as (select id from users where id=1) delete from users");
                    }
                }
                """;
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), code)).containsExactly(3, 4, 5);
        assertThat(RuleTests.lines(new DeleteWithoutWhereRule(), code)).containsExactly(7, 8, 10);
    }

    @Test
    public void migrationFilterSurvivesNestedQueriesAndDoesNotFlagBackfill() {
        ScanContext context = database().write("db/migration/V2__data.sql", """
                update users set login = (select login from people where id=1);
                update users set login = 'where';
                update users set login = 'a' where id=2;
                alter table users add enabled int;
                update users set enabled = 1;
                delete from users where exists (select 1 from people);
                """).context();
        assertThat(new SqlChangeWithoutWhereRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(1, 2);
    }

    @Test
    public void reportsReferencesToRemovedButNotUnknownTablesIncludingStarProjection() {
        ScanContext context = database().write("db/migration/V2__tables.sql", """
                alter table users rename to accounts;
                select * from users;
                drop table orders;
                """).source("Repo.java", """
                interface Repo {
                    @NativeQuery("select * from users") Object legacy();
                    @NativeQuery("select * from accounts") Object current();
                    @NativeQuery("select * from external") Object external();
                    @NativeQuery("select a.id from accounts a join orders o on a.id=o.user_id") Object oldJoin();
                }
                """).context();
        List<Violation> findings = new ObsoleteSqlTableRule().checkContext(context);
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(2, 2, 5);
        assertThat(findings).anySatisfy(issue -> assertThat(issue.message()).contains("accounts", "V2__tables.sql:1"));
    }

    @Test
    public void recreatedTablesAndCompatibilityViewsRemainQueryable() {
        ScanContext context = database().write("db/migration/V2__tables.sql", """
                alter table users rename to accounts;
                create or replace view users as select * from accounts;
                drop table orders;
                create table orders(id bigint);
                """).source("Repo.java", """
                interface Repo {
                    @NativeQuery("select * from users") Object legacy();
                    @NativeQuery("select * from orders") Object current();
                }
                """).context();
        assertThat(new ObsoleteSqlTableRule().checkContext(context)).isEmpty();
    }

    @Test
    public void distinguishesAlwaysTrueWhereFromTheBeginningOfARealFilter() {
        String code = """
                class Dao {
                    void clear(JdbcTemplate jdbc) {
                        jdbc.update("delete from users where 1 = 1");
                        jdbc.update("delete from users where (true)");
                        jdbc.update("delete from users where 1 = 1 and id = ?", id);
                        jdbc.update("delete from users where false");
                        jdbc.update("delete from users where id = 1");
                        jdbc.update("update users set login='x' where (0=0)");
                        jdbc.update("update users set login='y' where true and id = 1");
                    }
                }
                """;
        assertThat(RuleTests.lines(new DeleteWithoutWhereRule(), code)).containsExactly(3, 4);
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), code)).containsExactly(8);
    }

    @Test
    public void suppressesOnlyDeletesFollowedByReloadOfTheSameTable() {
        ScanContext context = new ProjectFixture(directory).write("V1__data.sql", """
                insert into settings(id) values(1);
                delete from settings;
                delete from archive.settings;
                insert into public.settings(id) values (2);
                delete from countries;
                insert into countries(id) values (3);
                delete from sessions where 1=1;
                """).context();
        assertThat(new SqlChangeWithoutWhereRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(2, 3, 7);
    }

    @Test
    public void preservesOffsetsAndSkipsCommentsDoubledQuotesAndFunctionBodies() {
        String sql = "select 'it''s :s', \"where\", $body$ WHERE :x $body$ /* a /* b */ c */ -- :x\nwhere id = :id";
        String masked = SqlLexer.mask(sql);
        assertThat(masked).hasSameSizeAs(sql).doesNotContain(":s", ":x", "WHERE").endsWith("\nwhere id = :id");
        assertThat(masked.indexOf(":id")).isEqualTo(sql.indexOf(":id"));
        assertThat(SqlLexer.complete("select 'oops")).isFalse();
        assertThat(SqlLexer.complete("select $tag$ :param")).isFalse();
        assertThat(SqlLexer.complete("select /* unterminated")).isFalse();
        assertThat(SqlTokens.parse("delete from t where (a=1").singleStatement()).isFalse();
    }
}
