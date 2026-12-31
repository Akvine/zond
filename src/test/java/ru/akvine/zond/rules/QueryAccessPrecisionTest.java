package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.FunctionOnColumnInWhereRule;
import ru.akvine.zond.rules.performance.LikeWithLeadingWildcardRule;
import ru.akvine.zond.rules.performance.QueryWithoutIndexRule;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.PredicatePaths;
import ru.akvine.zond.rules.support.sql.QuerySpan;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

public class QueryAccessPrecisionTest {
    private static final String SCHEMA = """
            create table invoices(id int primary key, customer int, sequence_no int, name varchar(32),
                currency varchar(8), active boolean, total int);
            create index ix_customer on invoices(customer, sequence_no);
            create unique index ix_name on invoices(name);
            create table events(id int primary key, invoice_id int, source_id int);
            create index by_invoice on events(invoice_id);
            """;
    private static final Pattern SCANNED = Pattern.compile("scanCount: (\\d+)");
    private static final int ROWS = 1024;
    private final QueryWithoutIndexRule index = new QueryWithoutIndexRule();
    private final FunctionOnColumnInWhereRule function = new FunctionOnColumnInWhereRule();
    private final LikeWithLeadingWildcardRule like = new LikeWithLeadingWildcardRule();

    @TempDir
    public Path directory;

    public ScanContext context(String sql, String ddl) {
        String java = """
                class Report {
                    public void load(JdbcTemplate jdbc) {
                        String query = "%s";
                        jdbc.queryForList(query);
                    }
                }
                """.formatted(sql.replace("\\", "\\\\").replace("\"", "\\\""));
        return new ProjectFixture(directory).write("db/migration/V1__schema.sql", ddl)
                .source("Report.java", java).context();
    }

    public int observed(String sql) throws SQLException {
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:");
             Statement statement = db.createStatement()) {
            statement.execute(SCHEMA);
            statement.execute("insert into invoices select x,x,x,'Q'||x,'EUR',true,x from system_range(1," + ROWS + ")");
            statement.execute("insert into events select x,x,x from system_range(1," + ROWS + ")");
            statement.execute("analyze");
            try (ResultSet result = statement.executeQuery("explain analyze " + sql)) {
                assertThat(result.next()).isTrue();
                int scanned = 0;
                Matcher counts = SCANNED.matcher(result.getString(1));
                while (counts.find()) {
                    scanned = Math.max(scanned, Integer.parseInt(counts.group(1)));
                }
                assertThat(scanned).isPositive();
                return scanned;
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select * from invoices where sequence_no=20",
            "select * from invoices where customer=20",
            "select * from invoices where (sequence_no=20 or total=30) and customer=20",
            "select * from invoices where customer=20 or total=30",
            "select * from invoices where total between 15 and 18 and customer=16",
            "select * from invoices where total between 15 and 18 and active=true",
            "select * from invoices where total in (14,22,44)",
            "select * from invoices where total=17 and name='Q17'",
            "select * from invoices where 42=total",
            "select * from invoices where total = cast('114' as int)",
            "select * from invoices where total > 1016 /* customer=100 */",
            "select * from invoices where lower(name)='q44'",
            "select * from invoices where 'q44'=lower(name)",
            "select * from invoices i where upper(trim(i.name))='Q44'",
            "select * from invoices where lower(\"NAME\")='q44' and id=44",
            "select * from invoices where name=upper('q44')",
            "select * from invoices where customer + 1 = 45",
            "select * from invoices where 45 = customer + 1",
            "select * from invoices where customer + sequence_no = 44",
            "select * from invoices where customer + sequence_no = 44 and id = 22",
            "select * from invoices where concat(lower(name), lower(currency)) like '%eur'",
            "select * from invoices where concat(name, ' ', currency) like '%EUR' and customer=22",
            "select * from invoices where lower(name || currency) = 'q22eur'",
            "select * from invoices where name = upper(concat('Q','22'))",
            "select * from invoices where cast(customer as varchar)='44'",
            "select * from invoices where name like 'Q411%'",
            "select * from invoices where name like '_411'",
            "select * from invoices where upper(name) like upper('%21')",
            "select * from invoices where name like ('%' || '21')",
            "select * from invoices where name like '%21' and customer=21",
            "select * from invoices where id = 21 /* name like '%1' */",
            "select * from invoices where id = 22 and 'a' like '%a'",
            "select * from invoices i join events e on e.source_id=i.id where i.id=33",
            "select * from invoices i join events e on e.invoice_id=i.id where i.id=33",
            "select * from invoices i left join events e on e.source_id=i.id where i.id=33",
            "select * from invoices i join events e on i.id=e.source_id where e.id=33",
            "select * from invoices i join events e on i.id=e.source_id and i.id=e.invoice_id where i.id=33"
    })
    public void agreesWithActualVisitsOnSelectiveAndUnindexedData(String sql) throws SQLException {
        ScanContext context = context(sql, SCHEMA);
        List<Violation> issues = new ArrayList<>(index.checkContext(context));
        issues.addAll(function.checkContext(context));
        issues.addAll(like.checkContext(context));
        assertThat(issues).as(sql).hasSize(observed(sql) >= ROWS ? 1 : 0);
        assertThat(issues).allSatisfy(issue -> {
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(issue.message()).doesNotContain("q44", "Q44", "411", "EUR");
        });
    }

    @Test
    public void partialIndexesRequireThePredicateInEveryBranch() {
        String ddl = SCHEMA + "create index ix on invoices(total) where active and currency='EUR';";
        String base = "select id from invoices where total=42 and ";
        assertThat(index.checkContext(context(base + "active=true and currency='EUR'", ddl))).isEmpty();
        assertThat(index.checkContext(context(base + "active=false and currency='EUR'", ddl))).hasSize(1);
        assertThat(index.checkContext(context(base + "active=true and currency='USD'", ddl))).hasSize(1);
        assertThat(index.checkContext(context(base + "active=true and currency=:region", ddl))).hasSize(1);
        assertThat(index.checkContext(context(base + "active=true and (currency='EUR' or currency='USD')", ddl)))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("OR").doesNotContain("USD"));
    }

    @Test
    public void nonNullLookupAndIndexLifecycle() {
        String ddl = SCHEMA + "create index ix on invoices(total) where total is not null;";
        String base = "select id from invoices where total";
        assertThat(index.checkContext(context(base + "=?", ddl))).isEmpty();
        assertThat(index.checkContext(context(base + " is null", ddl))).hasSize(1);
        assertThat(index.checkContext(context(base + "=?", ddl + "drop index ix;"))).hasSize(1);
        String rename = ddl + "alter table invoices rename column total to amount;";
        assertThat(index.checkContext(context("select id from invoices where amount=?", rename))).isEmpty();
    }

    @Test
    public void expressionIndexOnlyCoversTheExpressionAndItsLeadingColumnMatters() {
        String query = "select id from invoices where currency=?";
        assertThat(index.checkContext(context(query, SCHEMA + "create index ix on invoices(lower(currency));"))).hasSize(1);
        assertThat(index.checkContext(context(query, SCHEMA + "create index ix on invoices(currency,lower(name));"))).isEmpty();
        String normalized = "select id from invoices where lower(currency)=?";
        String ddl = SCHEMA + "create index ix on invoices(lower(currency));";
        assertThat(function.checkContext(context(normalized, ddl))).isEmpty();
        assertThat(function.checkContext(context(normalized, ddl + "drop index ix;"))).hasSize(1);
    }

    @Test
    public void capsCombinationsAndDisregardsAConditionInsideTheSubquery() {
        String predicate = ("(total=1 or customer=1) and ").repeat(20) + "sequence_no=?";
        SqlTokens tokens = SqlTokens.parse(predicate);
        assertThat(new PredicatePaths(tokens).alternatives(new QuerySpan(0, tokens.size()))).isEmpty();
        String sql = "select id from invoices where total=? and id in (select id from events where id=?)";
        assertThat(index.checkContext(context(sql, SCHEMA))).extracting(Violation::message).singleElement().asString()
                .contains("invoices.total");
    }

    @Test
    public void usesHibernateJoinColumnsInBothDirectionsAndForImplicitPaths() {
        String tables = """
                create table accounts(id bigint primary key, title varchar(40), tax_number varchar(20), region int);
                create index ix_region on accounts(region);
                create table entries(id bigint primary key, account_fk bigint, ref bigint, total int);
                create index ix_account on entries(account_fk);
                """;
        String source = """
                @Entity @Table(name="accounts") class Account {
                    @Id Long id;
                    Integer region;
                    @Column(name="tax_number") String number;
                    @OneToMany(mappedBy="account") List<Entry> transactions;
                    @OneToMany(mappedBy="alternate") List<Entry> other;
                    String title;
                }
                @Entity @Table(name="entries") class Entry {
                    @Id Long id;
                    @ManyToOne @JoinColumn(name="account_fk") Account account;
                    @ManyToOne @JoinColumn(name="ref") Account alternate;
                    int total;
                }
                interface EntryRepository extends JpaRepository<Entry, Long> {
                    @Query("select e from Entry e join e.account a where a.id = :id and e.total>1") List<Entry> indexed(Long id);
                    @Query("select e from Entry e join e.alternate a where a.region=:r") List<Entry> missing(int r);
                    @Query("from Account a join a.transactions e where a.region=:r and e.total=10") List<Account> inverse(int r);
                    @Query("from Account a join a.other e where a.region=:r") List<Account> other(int r);
                    @Query("from Entry e where e.account.region=:r") List<Entry> implicit(int r);
                    @Query("from Entry e where e.alternate.region=:r") List<Entry> implicitSlow(int r);
                    @Query("from Entry e where e.alternate.id=:id") List<Entry> foreignOnly(Long id);
                    @Query("from Entry e where e.id=:id and e.account.number=:no") List<Entry> narrow(Long id,String no);
                    @Query("from Entry e where concat(lower(e.account.number),lower(e.account.title)) like %:q%")
                    List<Entry> findPattern(String q);
                    @Query("from Entry e where e.id=:id and concat(e.account.number,e.account.title) like %:q%")
                    List<Entry> byId(Long id, String q);
                }
                """;
        ProjectFixture project = new ProjectFixture(directory).write("schema.sql", tables).source("Entry.java", source);
        assertThat(project.check(index)).extracting(Violation::line).containsExactly(17, 19, 21, 22);
        assertThat(project.check(like)).extracting(Violation::line).containsExactly(24);
        assertThat(project.check(index)).allSatisfy(issue -> assertThat(issue.message()).contains("entries.ref"));
        project.write("schema.sql", tables + "create index ix_ref on entries(ref);");
        assertThat(project.check(index)).isEmpty();
    }

    @Test
    public void separatesNamedQueryOperatorsAndDisjunctions() {
        String java = """
                @Entity @Table(name="invoices") class Invoice {
                    @Id int id;
                    String currency;
                    String name;
                    int total;
                    int customer;
                }
                interface InvoiceRepository extends JpaRepository<Invoice,Integer> {
                    List<Invoice> findByCurrencyOrName(String currency, String name);
                    List<Invoice> findByCurrencyAndCustomerOrName(String currency, int customer, String name);
                    List<Invoice> findByNameIgnoreCase(String name);
                    List<Invoice> findByNameStartingWithIgnoreCase(String name);
                    List<Invoice> findByNameIgnoreCaseAndCustomer(String name, int customer);
                    List<Invoice> findByCurrencyAndNameAllIgnoreCase(String currency, String name);
                    List<Invoice> findByNameEndingWith(String name);
                    List<Invoice> findByCurrencyContaining(String text);
                    List<Invoice> findByNameStartingWith(String name);
                    List<Invoice> findByCustomerAndNameContaining(int customer, String name);
                }
                """;
        ProjectFixture project = new ProjectFixture(directory).write("schema.sql", SCHEMA).source("Invoice.java", java);
        assertThat(project.check(index)).extracting(Violation::line).containsExactly(9);
        assertThat(project.check(function)).extracting(Violation::line).containsExactly(11, 12, 14);
        assertThat(project.check(like)).extracting(Violation::line).containsExactly(15, 16);
        project.write("schema.sql", SCHEMA + "create index ci on invoices(upper(name));");
        assertThat(project.check(function)).isEmpty();
    }

    @Test
    public void respectsOracleNumberFlagsAndDoesNotAdvertiseAnIndexForASoftDeleteFlag() {
        String schema = "create table bills(id number primary key, deleted number(1), display varchar2(24));";
        String java = """
                @Entity @Table(name="bills") class Bill {
                    @Id Long id;
                    @Column(name="deleted") boolean removed;
                    @Column(name="display") String title;
                }
                interface Bills extends JpaRepository<Bill,Long> {
                    @Query("from Bill b where b.removed=false") List<Bill> active();
                    @Query("from Bill b where b.removed=false and b.title=:q") List<Bill> lookup(String q);
                }
                """;
        ProjectFixture project = new ProjectFixture(directory).write("schema.sql", schema).source("Bill.java", java);
        assertThat(project.check(index)).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(8);
            assertThat(issue.message()).contains("bills.display");
        });
    }

    @Test
    public void partialExpressionIndexRequiresTheMatchingFilterEvenAfterRenames() {
        String ddl = SCHEMA + "create index norm on invoices(lower(currency)) where active=true;";
        String base = "select id from invoices where lower(currency)=?";
        assertThat(function.checkContext(context(base + " and active=true", ddl))).isEmpty();
        assertThat(function.checkContext(context(base + " and active=false", ddl))).hasSize(1);
        assertThat(function.checkContext(context(base, ddl))).hasSize(1);
        String rename = ddl + "alter table invoices rename column active to enabled;"
                + "alter table invoices rename column currency to symbol;"
                + "alter table invoices rename to bills;";
        String query = "select id from bills where lower(symbol)=? and enabled=true";
        assertThat(function.checkContext(context(query, rename))).isEmpty();
        assertThat(function.checkContext(context(query, rename + "drop index norm;"))).hasSize(1);
    }

    @Test
    public void operatorsAndQuotedNamesDoNotExposeSearchValues() {
        String query = "select * from invoices i where lower(i.\"CURRENCY\")='external-input'";
        assertThat(function.checkContext(context(query, SCHEMA))).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("invoices.currency").doesNotContain("external-input"));
        assertThat(like.checkContext(context("select id from invoices where name like '!_X' escape '!'", SCHEMA))).isEmpty();
        assertThat(like.checkContext(context("select id from invoices where name like '__X' escape '_'", SCHEMA))).isEmpty();
        assertThat(like.checkContext(context("select id from invoices where name like '_X' escape '!'", SCHEMA))).hasSize(1);
    }
}
