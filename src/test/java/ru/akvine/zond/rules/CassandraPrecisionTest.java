package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.CqlCollectionElementTypeRule;
import ru.akvine.zond.rules.logical.CqlCollectionLiteralRule;
import ru.akvine.zond.rules.logical.CqlCollectionNestingRule;
import ru.akvine.zond.rules.logical.CqlCounterMutationRule;
import ru.akvine.zond.rules.logical.CqlDistinctSelectionRule;
import ru.akvine.zond.rules.logical.CqlDuplicateColumnRule;
import ru.akvine.zond.rules.logical.CqlInvalidAssignmentRule;
import ru.akvine.zond.rules.logical.CqlLimitRangeRule;
import ru.akvine.zond.rules.logical.CqlLiteralTypeRule;
import ru.akvine.zond.rules.logical.CqlNullCollectionMemberRule;
import ru.akvine.zond.rules.logical.CqlSortClusteringRule;
import ru.akvine.zond.rules.logical.CqlStaticUpdateRule;
import ru.akvine.zond.rules.logical.CqlUnknownColumnRule;
import ru.akvine.zond.rules.logical.CqlWriteKeyRule;
import ru.akvine.zond.rules.logical.CqlWriteRestrictionRule;
import ru.akvine.zond.rules.performance.CqlFilteringRequirementRule;
import ru.akvine.zond.rules.logical.NullableColumnInQueryRule;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.cql.CqlLexer;
import ru.akvine.zond.rules.support.cql.CqlTokens;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class CassandraPrecisionTest {
    private static final String SCHEMA = """
            @@schema.cql
            CREATE TABLE sales.items (
                tenant int, bucket int, seq int, region text, paid int, notes list<text>, fees map<text,int>,
                total int STATIC, PRIMARY KEY ((tenant,bucket),seq,region)
            ) WITH CLUSTERING ORDER BY (seq DESC, region ASC);
            """;

    @Test
    public void commentsAndQuotedIdentifiersAreNotKeywordsOrStatementBoundaries() {
        String script = """
                -- SELECT unknown FROM sales.items;
                /* UPDATE sales.items SET total=3; */
                CREATE TABLE "Orders" ("id" int PRIMARY KEY, "ID" text, "order" text);
                INSERT INTO "Orders"("id","ID") VALUES (2,'one;it''s /* not a comment */');
                SELECT "ID" FROM "Orders"; // another ; separator
                SELECT "Id" FROM "Orders";
                """;
        List<CqlTokens> parsed = CqlLexer.read(script);
        assertThat(parsed).hasSize(4);
        assertThat(parsed.get(2).symbol(1)).isEmpty();
        assertThat(parsed.get(2).name(1)).isEqualTo("ID");
        ScanContext context = sample("@@db/quoted.cql\n" + script);
        assertThat(new CqlDuplicateColumnRule().checkContext(context)).isEmpty();
        assertThat(new CqlUnknownColumnRule().checkContext(context)).extracting(Violation::line).containsExactly(6);
    }

    @Test
    public void schemaChangesApplyAtTheMigrationVersionAndThenToJava() {
        ScanContext context = sample("""
                @@db/V10__new.cql
                SELECT cost FROM sales.accounts;
                ALTER TABLE sales.accounts DROP cost;
                SELECT cost FROM sales.accounts;
                @@db/V2__add.cql
                ALTER TABLE sales.accounts ADD cost int;
                @@db/V1__init.cql
                CREATE TABLE sales.accounts (id int PRIMARY KEY, owner text);
                @@Store.java
                import com.datastax.oss.driver.api.core.CqlSession;
                class Store {
                    public Object read(CqlSession session) {
                        return session.prepare("SELECT cost FROM sales.accounts WHERE id=?");
                    }
                }
                """);
        List<Violation> findings = new CqlUnknownColumnRule().checkContext(context);
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(3, 4);
        assertThat(findings).extracting(issue -> issue.file().getFileName().toString())
                .containsExactlyInAnyOrder("V10__new.cql", "Store.java");
    }

    @Test
    public void statementContextCanBeAmbiguousAcrossKeyspaces() {
        String tables = SCHEMA + """
                CREATE TABLE other.items(id int PRIMARY KEY, address text);
                SELECT address FROM items;
                USE other;
                SELECT address FROM items;
                USE sales;
                SELECT address FROM items;
                """;
        assertThat(new CqlUnknownColumnRule().checkContext(sample(tables))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM sales.items WHERE tenant=? AND bucket=?",
            "SELECT * FROM sales.items WHERE tenant IN (1,2) AND bucket=2",
            "SELECT * FROM sales.items WHERE tenant=1 AND bucket=2 AND seq>=3 AND seq<=7",
            "SELECT * FROM sales.items WHERE paid=1 ALLOW FILTERING",
            "SELECT * FROM sales.items WHERE token(tenant,bucket) > token(1,2)",
            "SELECT * FROM sales.items WHERE fees CONTAINS KEY 'vat' ALLOW FILTERING"
    })
    public void supportedOrUnknownAccessPlansAreNotMistakenForMissingIndexes(String query) {
        assertThat(new CqlFilteringRequirementRule().checkContext(sample(SCHEMA + query))).isEmpty();
    }

    @Test
    public void explicitIndexAndClusteredOrderChangeThePlan() {
        String byStatus = "SELECT * FROM sales.items WHERE paid=1;";
        CqlFilteringRequirementRule filtering = new CqlFilteringRequirementRule();
        assertThat(filtering.checkContext(sample(SCHEMA + byStatus))).hasSize(1);
        assertThat(filtering.checkContext(sample(SCHEMA + "CREATE INDEX paid_ix ON sales.items(paid);" + byStatus)))
                .isEmpty();
        String read = SCHEMA + "SELECT * FROM sales.items WHERE tenant=1 AND bucket=2 ";
        CqlSortClusteringRule sort = new CqlSortClusteringRule();
        assertThat(sort.checkContext(sample(read + "ORDER BY region ASC"))).hasSize(1);
        assertThat(sort.checkContext(sample(read + "AND seq=3 ORDER BY region ASC"))).isEmpty();
        assertThat(sort.checkContext(sample(read + "ORDER BY seq ASC,region DESC"))).isEmpty();
        assertThat(sort.checkContext(sample(read + "ORDER BY seq ASC,region ASC"))).hasSize(1);
    }

    @Test
    public void onlyStaticInsertNeedsNoClusteringKey() {
        String query = SCHEMA + "INSERT INTO sales.items(tenant,bucket,total) VALUES(1,2,0);";
        CqlWriteKeyRule rule = new CqlWriteKeyRule();
        assertThat(rule.checkContext(sample(query))).isEmpty();
        assertThat(rule.checkContext(sample(query.replace("bucket,total", "bucket,paid")))).hasSize(1);
        assertThat(rule.checkContext(sample(SCHEMA + "DELETE FROM sales.items WHERE tenant=1 AND bucket=2 AND seq>=0")))
                .isEmpty();
    }

    @Test
    public void distinguishesContainerShapeFromBadLiteralAndAllowsRemovingSetOfMapKeys() {
        String update = SCHEMA + "UPDATE sales.items SET %s WHERE tenant=1 AND bucket=1 AND seq=3 AND region='a';";
        CqlLiteralTypeRule literal = new CqlLiteralTypeRule();
        assertThat(literal.checkContext(sample(update.formatted("fees['vat']='10'")))).hasSize(1);
        assertThat(literal.checkContext(sample(update.formatted("fees['vat']=10")))).isEmpty();
        assertThat(literal.checkContext(sample(update.formatted("notes[1]='a'")))).isEmpty();
        assertThat(literal.checkContext(sample(update.formatted("notes['bad']='a'")))).hasSize(1);
        CqlCollectionLiteralRule collection = new CqlCollectionLiteralRule();
        assertThat(collection.checkContext(sample(update.formatted("fees=fees-{'vat':10}")))).hasSize(1);
        assertThat(collection.checkContext(sample(update.formatted("fees=fees-{'vat'}")))).isEmpty();
        assertThat(collection.checkContext(sample(update.formatted("fees={}")))).isEmpty();
        assertThat(new CqlNullCollectionMemberRule().checkContext(sample(update.formatted("fees={'k':null}")))).hasSize(1);
        assertThat(new CqlNullCollectionMemberRule().checkContext(sample(update.formatted("fees=null")))).isEmpty();
    }

    @Test
    public void handlesNestedFrozenCollectionsAndCounters() {
        String table = "@@schema.cql\nCREATE TABLE t(id int PRIMARY KEY, members %s);";
        CqlCollectionNestingRule nested = new CqlCollectionNestingRule();
        assertThat(nested.checkContext(sample(table.formatted("list<list<int>>")))).hasSize(1);
        assertThat(nested.checkContext(sample(table.formatted("frozen<list<list<int>>>")))).isEmpty();
        assertThat(nested.checkContext(sample(table.formatted("list<frozen<list<int>>>")))).isEmpty();
        assertThat(nested.checkContext(sample(table.formatted("tuple<text,list<int>>")))).isEmpty();
        assertThat(new CqlCollectionElementTypeRule().checkContext(sample(table.formatted("map<int,counter>"))))
                .hasSize(1);
    }

    @Test
    public void relationalAndCassandraContractsStaySeparateEvenInOneJavaFile() {
        String source = SCHEMA + """
                @@Store.java
                import com.datastax.oss.driver.api.core.CqlSession;
                import com.datastax.oss.driver.api.core.cql.SimpleStatement;
                import org.springframework.data.cassandra.repository.Query;
                interface Store {
                    @Query("SELECT max(paid) FROM sales.items")
                    int maximum();
                    @Query("SELECT unknown FROM sales.items")
                    List<Item> all();
                    @org.springframework.data.jpa.repository.Query("SELECT max(i.paid) FROM Item i")
                    int highest();
                    public default Object run(CqlSession session, java.sql.Statement jdbc) throws Exception {
                        String query = "SELECT * FROM sales.items LIMIT 0";
                        session.execute(query);
                        session.execute(SimpleStatement.newInstance("SELECT * FROM sales.items LIMIT -2"));
                        return jdbc.execute("SELECT * FROM sales.items LIMIT 0");
                    }
                }
                """;
        ScanContext context = sample(source);
        assertThat(new CqlUnknownColumnRule().checkContext(context)).hasSize(1);
        assertThat(new CqlLimitRangeRule().checkContext(context)).extracting(Violation::line).containsExactlyInAnyOrder(13, 14);
        assertThat(new NullableColumnInQueryRule().checkContext(context)).extracting(Violation::line).containsExactly(10);
        assertThat(SqlSources.of(context)).extracting(SqlSources.Query::text)
                .containsExactlyInAnyOrder("SELECT max(i.paid) FROM Item i", "SELECT * FROM sales.items LIMIT 0");
        assertThat(QueryTexts.of(context)).extracting(QueryTexts.QueryText::text)
                .containsExactlyInAnyOrder("SELECT max(i.paid) FROM Item i", "SELECT * FROM sales.items LIMIT 0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"List<Integer>", "Stream<Integer>", "Page<Integer>", "Mono<Integer>", "Integer[]", "Optional<Integer>"})
    public void aggregateInsideContainerDoesNotImplyNullReturnOfMethod(String result) {
        String query = "interface Receipts { @Query(\"select max(i.qty) from Item i\") %s read(); }";
        NullableColumnInQueryRule rule = new NullableColumnInQueryRule();
        assertThat(rule.checkContext(sample(query.formatted(result)))).isEmpty();
        assertThat(rule.checkContext(sample(query.formatted("int")))).hasSize(1);
    }

    @Test
    public void distinctWildcardExpandsOnlyWhenTheTableIsKnown() {
        ScanContext context = sample("""
                @@schema.cql
                CREATE TABLE singleton(id int PRIMARY KEY);
                CREATE TABLE events(id int, seq int, status text STATIC, PRIMARY KEY(id,seq));
                SELECT DISTINCT * FROM singleton;
                SELECT DISTINCT * FROM events;
                SELECT DISTINCT id,status FROM events;
                SELECT DISTINCT * FROM unknown_table;
                """);
        assertThat(new CqlDistinctSelectionRule().checkContext(context)).extracting(Violation::line).containsExactly(4);
    }

    @Test
    public void deleteOfStaticColumnsIsPartitionScopedButRowDeletionAcceptsPrefixes() {
        ScanContext context = sample("""
                @@store.cql
                CREATE TABLE orders(site int, day int, num int, tag text STATIC, qty int, PRIMARY KEY(site,day,num));
                DELETE tag FROM orders WHERE site=3;
                DELETE tag FROM orders WHERE site=3 AND day>=1;
                DELETE tag FROM orders WHERE site=3 AND num=2;
                DELETE FROM orders WHERE site=3 AND day>=1;
                DELETE FROM orders WHERE site=3 AND num=5;
                UPDATE orders SET qty=1 WHERE site=3 AND num=2;
                UPDATE orders SET tag='ok' WHERE site=3;
                """);
        assertThat(new CqlStaticUpdateRule().checkContext(context)).extracting(Violation::line).containsExactlyInAnyOrder(3, 4);
        assertThat(new CqlWriteKeyRule().checkContext(context)).extracting(Violation::line).containsExactly(7);
        assertThat(new CqlWriteRestrictionRule().checkContext(context)).extracting(Violation::line).containsExactly(6);
    }

    @Test
    public void literalsRespectNativeTypesInAssignmentsCollectionsAndInLists() {
        ScanContext context = sample("""
                @@items.cql
                CREATE TABLE goods(id text PRIMARY KEY, unit smallint, active boolean, price decimal, tags set<text>, src blob);
                SELECT * FROM goods WHERE id IN ('abc', ?, 1);
                SELECT * FROM goods WHERE id IN ('abc', ?, :last);
                SELECT * FROM goods WHERE id IN ?;
                UPDATE goods SET unit=-2.5 WHERE id=?;
                UPDATE goods SET active='false' WHERE id=?;
                UPDATE goods SET unit=12e3 WHERE id=?;
                UPDATE goods SET tags={'a',false} WHERE id=?;
                UPDATE goods SET unit=-32768, active=false, price=-3.75, tags={'ok'}, src=0xab12 WHERE id=?;
                UPDATE goods SET price=1.5e4 WHERE id=?;
                UPDATE goods SET unit=0xab12 WHERE id=?;
                """);
        assertThat(new CqlLiteralTypeRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(2, 5, 6, 7, 8, 11);
    }

    @Test
    public void counterDeltaMustBeNumericAndUseTheSameColumn() {
        ScanContext context = sample("""
                @@counters.cql
                CREATE TABLE hits(day int PRIMARY KEY, requests counter, errors counter);
                UPDATE hits SET requests=errors+1 WHERE day=1;
                UPDATE hits SET requests=requests+'one' WHERE day=1;
                UPDATE hits SET requests=3 WHERE day=1;
                UPDATE hits SET requests=requests+1, errors=errors-? WHERE day=1;
                CREATE TABLE rejected(id int PRIMARY KEY, hits frozen<list<counter>>);
                """);
        assertThat(new CqlLiteralTypeRule().checkContext(context)).extracting(Violation::line).containsExactly(3);
        assertThat(new CqlInvalidAssignmentRule().checkContext(context)).extracting(Violation::line).containsExactly(2);
        assertThat(new CqlCounterMutationRule().checkContext(context)).extracting(Violation::line).containsExactly(4);
        assertThat(new CqlCollectionElementTypeRule().checkContext(context)).extracting(Violation::line).containsExactly(6);
        assertThat(new CqlCollectionNestingRule().checkContext(context)).isEmpty();
    }

    @Test
    public void uuidIsOneLiteralEvenWithAHexLetterAtTheBeginning() {
        ScanContext context = sample("""
                @@log.cql
                CREATE TABLE changes(id uuid PRIMARY KEY, rev timeuuid, tag text, mode tinyint);
                UPDATE changes SET rev=bf820d4e-7db4-11ef-9b1c-97a3aa734b2a, mode=0x1f
                WHERE id=2e710bb4-f433-44df-a886-91e790332425;
                UPDATE changes SET rev=bf820d4e-7db4-41ef-9b1c-97a3aa734b2a WHERE id=?;
                UPDATE changes SET tag=bf820d4e-7db4-11ef-9b1c-97a3aa734b2a WHERE id=?;
                SELECT * FROM changes WHERE id IN (22,?);
                SELECT * FROM changes WHERE id='2e710bb4-f433-44df-a886-91e790332425';
                """);
        assertThat(new CqlLiteralTypeRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(4, 5, 6, 7);
        assertThat(new CqlInvalidAssignmentRule().checkContext(context)).isEmpty();
    }

    @Test
    public void numericDateTimeAndTimestampHaveDifferentDomains() {
        ScanContext context = sample("""
                @@cutoffs.cql
                CREATE TABLE cutoffs(id int PRIMARY KEY, unit time, day date, moment timestamp, size varint);
                INSERT INTO cutoffs(id, unit, day, moment) VALUES (1, 0, 0, -9223372036854775808);
                INSERT INTO cutoffs(id, unit, day, size) VALUES (2, 86399999999999, 4294967295, 9223372036854775808);
                UPDATE cutoffs SET unit=86400000000000 WHERE id=1;
                UPDATE cutoffs SET unit=-1 WHERE id=1;
                UPDATE cutoffs SET day=4294967296 WHERE id=1;
                UPDATE cutoffs SET day=-1 WHERE id=1;
                UPDATE cutoffs SET moment=9223372036854775808 WHERE id=1;
                """);
        assertThat(new CqlLiteralTypeRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(4, 5, 6, 7, 8);
    }
}
