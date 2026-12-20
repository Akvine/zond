package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DaoQueryParameterMismatchRule;
import ru.akvine.zond.rules.logical.JdbcBeanPropertyMappingRule;
import ru.akvine.zond.rules.logical.JdbcColumnTypeMismatchRule;
import ru.akvine.zond.rules.logical.JdbcLossyConversionRule;
import ru.akvine.zond.rules.logical.JdbcScalarProjectionRule;
import ru.akvine.zond.rules.logical.NullableAggregateUnboxingRule;
import ru.akvine.zond.rules.logical.ResultSetColumnIndexRule;
import ru.akvine.zond.rules.logical.ResultSetColumnLabelRule;
import ru.akvine.zond.rules.support.SqlProjection;

import static org.assertj.core.api.Assertions.assertThat;

public class JdbcResultContractsTest {
    private static final String DAO = """
            class LedgerDao {
                JdbcTemplate jdbc;
                NamedParameterJdbcTemplate named;
                public int twoColumns() {
                    return jdbc.queryForObject("select count(*) as n, max(id) as last_id from ledger", Integer.class);
                }
                public int count() {
                    return jdbc.queryForObject("select count(*) as n from ledger", Integer.class);
                }
                public void read() {
                    jdbc.query("select id as payment_id from ledger", (rs, row) -> rs.getInt("invoice_id"));
                    jdbc.query("select id as payment_id from ledger", (rs, row) -> rs.getInt("payment_id"));
                    jdbc.query("select id from ledger", (rs, row) -> rs.getInt(2));
                    jdbc.query("select id from ledger", (rs, row) -> rs.getInt(1));
                }
                public int emptyMaximum() {
                    return jdbc.queryForObject("select max(id) from ledger where id < 0", Integer.class);
                }
                public int safe() {
                    return jdbc.queryForObject("select coalesce(max(id), 0) from ledger", Integer.class);
                }
                public Integer nullable() {
                    return jdbc.queryForObject("select sum(id) from ledger", Integer.class);
                }
                public static final class Filter {
                    public int getPaymentId() { return 5; }
                }
                public void parameters() {
                    named.queryForObject("select count(*) from ledger where id = :invoiceId",
                            new BeanPropertySqlParameterSource(new Filter()), Integer.class);
                    named.queryForObject("select count(*) from ledger where id = :paymentId",
                            new BeanPropertySqlParameterSource(new Filter()), Integer.class);
                    named.queryForObject("select count(*) from ledger where id = :invoiceId", Map.of("paymentId", 1), Integer.class);
                    named.queryForObject("select count(*) from ledger where id = :paymentId", Map.of("paymentId", 1), Integer.class);
                }
            }
            """;

    @Test
    public void fiveVerifiedJdbcFailuresEachHaveAnAdjacentValidControl() {
        ScanContext context = EnterpriseSamples.sample(DAO);
        assertThat(new JdbcScalarProjectionRule().checkContext(context)).extracting(Violation::line).containsExactly(5);
        assertThat(new ResultSetColumnLabelRule().checkContext(context)).extracting(Violation::line).containsExactly(11);
        assertThat(new ResultSetColumnIndexRule().checkContext(context)).extracting(Violation::line).containsExactly(13);
        assertThat(new NullableAggregateUnboxingRule().checkContext(context)).extracting(Violation::line).containsExactly(17);
        assertThat(RuleTests.lines(new DaoQueryParameterMismatchRule(), DAO)).containsExactly(29, 33);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select id, coalesce(total, 0) as amount from ledger",
            "select l.id, (select max(x) from ref) amount from ledger l",
            "select distinct id, 'a, b' as amount from ledger",
            "with data as (select x,y from source) select x id, y amount from data",
            "select l.id, sum(total) over (partition by x,y) as \"AMOUNT\" from ledger l",
            "select id, /* comma , from */ 2 amount from ledger",
            "select [id], price as [Amount] from ledger",
            "select id, quantity * price amount from ledger"
    })
    public void tokenizesOnlyTheOuterSelectList(String query) {
        SqlProjection projection = SqlProjection.select(query, null).orElseThrow();
        assertThat(projection.fixedWidth()).isTrue();
        assertThat(projection.labels()).containsExactly("id", "amount");
    }

    @Test
    public void handlesUnknownShapesAndDriverDefinedExpressionLabelsConservatively() {
        String source = """
                class Dao {
                    JdbcOperations jdbc;
                    public void query(String table) {
                        jdbc.queryForList("select t.* from ledger t", Integer.class);
                        jdbc.queryForList("select a, b from ledger");
                        jdbc.query("select * from ledger", (rs, row) -> rs.getInt(22));
                        jdbc.query("select sum(cost) from ledger", (rs, row) -> rs.getInt("sum"));
                        jdbc.query("select * from ledger", (rs, row) -> rs.getString("amount"));
                        jdbc.query("select id from " + table, (rs, row) -> rs.getString("name"));
                        jdbc.query("select * from ledger", (rs, row) -> rs.getInt(0));
                        jdbc.queryForList("select id, total from ledger", Integer.class);
                    }
                }
                """;
        assertThat(RuleTests.lines(new JdbcScalarProjectionRule(), source)).containsExactly(11);
        assertThat(RuleTests.lines(new ResultSetColumnIndexRule(), source)).containsExactly(10);
        assertThat(RuleTests.lines(new ResultSetColumnLabelRule(), source)).isEmpty();
    }

    @Test
    public void tracksTheRightCursorAndDoesNotCrossTwoSelects() {
        String source = """
                class Reporting {
                    public void load(Connection connection, Statement stmt) throws Exception {
                        try (PreparedStatement ps = connection.prepareStatement("select id from orders");
                             ResultSet data = ps.executeQuery();
                             ResultSet other = stmt.executeQuery("select id, total from orders")) {
                            while (data.next()) {
                                data.getLong(2);
                                data.getLong(1);
                                other.getLong(2);
                                other.getObject("other");
                                data.findColumn("id");
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new ResultSetColumnIndexRule(), source)).containsExactly(7);
        assertThat(RuleTests.lines(new ResultSetColumnLabelRule(), source)).containsExactly(10);
    }

    @Test
    public void bindsInlineLocalAnonymousAndNamedMappers() {
        String source = """
                class Reader implements RowMapper<Integer> {
                    public Integer mapRow(ResultSet rs, int index) { return rs.getInt("missing"); }
                }
                class Ledger {
                    JdbcTemplate jdbc;
                    public Integer map(ResultSet rs, int row) { return rs.getInt("bad"); }
                    public void list() {
                        RowMapper<Integer> mapper = (rs, row) -> rs.getInt("invalid");
                        jdbc.query("select id from ledger", mapper);
                        jdbc.query("select id from ledger", this::map);
                        jdbc.query("select id from ledger", new Reader());
                        jdbc.query("select id from ledger", new RowMapper<Integer>() {
                            public Integer mapRow(ResultSet result, int row) { return result.getInt("nope"); }
                        });
                        jdbc.query("select id from ledger", (rs, row) -> rs.getInt("ID"));
                    }
                }
                """;
        assertThat(RuleTests.lines(new ResultSetColumnLabelRule(), source)).containsExactlyInAnyOrder(2, 6, 8, 13);
    }

    @Test
    public void distinguishesSpringPartialStrictAndCompletelyUnmatchedMapping() {
        String source = """
                class Row {
                    public void setPaymentId(long value) {}
                    public void setCurrency(String code) {}
                }
                class Repo {
                    JdbcTemplate jdbc;
                    public void load() {
                        jdbc.query("select id as payment_id from t", new BeanPropertyRowMapper<>(Row.class));
                        jdbc.query("select id as wrong from t", new BeanPropertyRowMapper<>(Row.class));
                        jdbc.query("select id as payment_id from t", new BeanPropertyRowMapper<>(Row.class, true));
                        jdbc.query("select id as payment_id, currency from t", new BeanPropertyRowMapper<>(Row.class, true));
                        jdbc.query("select id as other from t", BeanPropertyRowMapper.newInstance(Row.class));
                        jdbc.query("select * from t", BeanPropertyRowMapper.newInstance(Row.class));
                    }
                }
                """;
        assertThat(RuleTests.lines(new JdbcBeanPropertyMappingRule(), source)).containsExactly(9, 10, 12);
    }

    @Test
    public void respectsRecordsLombokAndInheritedPropertiesAndSkipsUnknownParents() {
        String source = """
                record Filter(int invoiceId) {}
                class Base { public String getURL() { return ""; } }
                @Data class Criteria extends Base { private int customerId; }
                class External extends Unknown {}
                class Queries {
                    NamedParameterJdbcTemplate jdbc;
                    public void count(Criteria criteria, Filter filter, External external) {
                        jdbc.update("update t set id = :invoiceId", new BeanPropertySqlParameterSource(filter));
                        jdbc.update("update t set id = :paymentId", new BeanPropertySqlParameterSource(filter));
                        jdbc.update("update t set id = :customerId, url = :URL", new BeanPropertySqlParameterSource(criteria));
                        jdbc.update("update t set id = :paymentId", new BeanPropertySqlParameterSource(criteria));
                        jdbc.update("update t set id = :externalId", new BeanPropertySqlParameterSource(external));
                    }
                }
                """;
        assertThat(RuleTests.lines(new DaoQueryParameterMismatchRule(), source)).containsExactly(9, 11);
    }

    @Test
    public void tracksPrecisionTimeZonesAndColumnTypesFromAMigration() {
        ScanContext context = EnterpriseSamples.sample("""
                @@src/main/java/Ledger.java
                class Ledger {
                    JdbcTemplate jdbc;
                    public void read() {
                        jdbc.query("select amount from bills", (rs, row) -> rs.getDouble("amount"));
                        jdbc.query("select amount from bills", (rs, row) -> rs.getBigDecimal(1));
                        jdbc.query("select issued_at from bills", (rs, row) -> rs.getObject(1, LocalDateTime.class));
                        jdbc.query("select issued_at from bills", (rs, row) -> rs.getObject(1, OffsetDateTime.class));
                        jdbc.query("select issued_at from bills", (rs, row) -> rs.getLong(1));
                        jdbc.query("select amount from bills", (rs, row) -> rs.getDate(1));
                        jdbc.query("select amount from bills", (rs, row) -> rs.getBigDecimal(1).doubleValue());
                    }
                }
                @@src/main/resources/db/migration/V1__bills.sql
                create table bills (amount decimal(18, 2), issued_at timestamp with time zone);
                """);
        assertThat(new JdbcColumnTypeMismatchRule().checkContext(context)).extracting(Violation::line).containsExactly(8, 9);
        assertThat(new JdbcLossyConversionRule().checkContext(context)).extracting(Violation::line).containsExactly(4, 6, 10);
    }

    @Test
    public void sameBranchChoosesSqlAndColumnLabel() {
        String source = """
                class Dynamic {
                    JdbcTemplate jdbc;
                    public void read(boolean history) {
                        String sql = history ? "select past from ledger" : "select current_amount from ledger";
                        jdbc.query(sql, (rs, row) -> rs.getInt(history ? "past" : "current_amount"));
                        jdbc.query(sql, (rs, row) -> rs.getInt(history ? "future" : "current_amount"));
                    }
                }
                """;
        assertThat(RuleTests.lines(new ResultSetColumnLabelRule(), source)).containsExactly(6);
    }

    @Test
    public void nullableAggregateCanTravelThroughAnAliasOrResultSetGetter() {
        String source = """
                class Storage {
                    JdbcTemplate jdbc;
                    public int unsafe() {
                        Integer n = jdbc.queryForObject("select max(id) from ledger", Integer.class);
                        Integer alias = n;
                        return alias;
                    }
                    public int safe() {
                        Integer n = jdbc.queryForObject("select max(id) from ledger", Integer.class);
                        if (n == null) { return 0; }
                        return n;
                    }
                    public int fallback() {
                        Integer n = jdbc.queryForObject("select max(id) from ledger", Integer.class);
                        return n == null ? 0 : n;
                    }
                    public int expression() {
                        return jdbc.queryForObject("select sum(n) from ledger", Integer.class) + 1;
                    }
                    public void cursor() {
                        jdbc.query("select max(n) as top_n from ledger", (rs, row) -> rs.getObject("top_n", Integer.class).intValue());
                        jdbc.query("select max(n) from ledger", (rs, row) -> rs.getInt(1));
                        jdbc.query("select min(n) from ledger", (rs, row) -> rs.getBigDecimal(1).toString());
                        jdbc.query("select count(*) from ledger", (rs, row) -> rs.getBigDecimal(1).intValue());
                    }
                }
                """;
        assertThat(RuleTests.lines(new NullableAggregateUnboxingRule(), source)).containsExactlyInAnyOrder(4, 18, 21, 23);
    }

    @Test
    public void expandsWildcardsOnlyForASingleTableWithAKnownSchema() {
        ScanContext context = EnterpriseSamples.sample("""
                @@src/main/java/Ledger.java
                class Ledger {
                    JdbcTemplate jdbc;
                    public void read() {
                        jdbc.queryForObject("select b.* from bills as b", Integer.class);
                        jdbc.query("select * from bills", (rs, row) -> rs.getLong(3));
                        jdbc.query("select * from bills", (rs, row) -> rs.getObject("created"));
                        jdbc.query("select b.* from bills b", (rs, row) -> rs.getObject("issued_at"));
                        jdbc.query("select * from bills join others on bills.id=others.id", (rs, row) -> rs.getLong(3));
                        jdbc.query("select * from missing", (rs, row) -> rs.getLong(3));
                        jdbc.query("select details.* from bills", (rs, row) -> rs.getLong(3));
                    }
                }
                @@src/main/resources/db/migration/V1__bills.sql
                create table bills (id bigint primary key, issued_at date);
                """);
        assertThat(new JdbcScalarProjectionRule().checkContext(context)).extracting(Violation::line).containsExactly(4);
        assertThat(new ResultSetColumnIndexRule().checkContext(context)).extracting(Violation::line).containsExactly(5);
        assertThat(new ResultSetColumnLabelRule().checkContext(context)).extracting(Violation::line).containsExactly(6);
    }

    @Test
    public void classLiteralAsBindArgumentDoesNotTurnMapperIntoScalarQuery() {
        String source = """
                class Ledger {
                    JdbcTemplate jdbc;
                    NamedParameterJdbcTemplate named;
                    public void read(Object[] keys) {
                        jdbc.queryForObject("select a, b from pairs where type=?", (rs, row) -> 42, String.class);
                        jdbc.queryForList("select a, b from pairs where x=? and y=?", 0, String.class);
                        jdbc.queryForObject("select a, b from pairs where x=?", keys, Integer.class);
                        jdbc.queryForList("select a, b from pairs where x=?", new Object[]{2}, new int[]{4}, Long.class);
                        named.queryForObject("select a, b from pairs", Map.of(), String.class);
                    }
                }
                """;
        assertThat(RuleTests.lines(new JdbcScalarProjectionRule(), source)).containsExactlyInAnyOrder(7, 8, 9);
    }

    @Test
    public void concatenationDoesNotUnboxNullableStringsButArithmeticUnboxesNumbers() {
        String source = """
                class Ledger {
                    JdbcTemplate jdbc;
                    public void read(Integer offset) {
                        String s = jdbc.queryForObject("select max(name) from ledger", String.class);
                        String label = s + 0;
                        String value = 2 + jdbc.queryForObject("select max(name) from ledger", String.class);
                        String suffix = "X" + jdbc.queryForObject("select max(n) from ledger", Integer.class);
                        int sum = offset + jdbc.queryForObject("select max(n) from ledger", Integer.class);
                        jdbc.query("select max(name) from ledger", (rs, row) -> rs.getString(1) + 1);
                        jdbc.query("select max(n) from ledger", (rs, row) -> 1 + rs.getObject(1, Integer.class));
                    }
                }
                """;
        assertThat(RuleTests.lines(new NullableAggregateUnboxingRule(), source)).containsExactlyInAnyOrder(8, 10);
    }

    @Test
    public void strictMappingTracksLocalSetupOrderAndBranchesForEachMapperSeparately() {
        String source = """
                class Row {
                    public void setPaymentId(long id) {}
                    public void setCurrency(String currency) {}
                }
                class Ledger {
                    JdbcTemplate jdbc;
                    public void read(boolean strict) {
                        BeanPropertyRowMapper<Row> first = new BeanPropertyRowMapper<>();
                        first.setMappedClass(Row.class);
                        BeanPropertyRowMapper<Row> second = new BeanPropertyRowMapper<>(Row.class, true);
                        first.setCheckFullyPopulated(true);
                        second.setCheckFullyPopulated(false);
                        jdbc.query("select id as payment_id from ledger", first);
                        jdbc.query("select id as payment_id from ledger", second);
                        first.setCheckFullyPopulated(false);
                        jdbc.query("select id as payment_id from ledger", first);
                        if (strict) {
                            first.setCheckFullyPopulated(true);
                            jdbc.query("select id as payment_id from ledger", first);
                        }
                        jdbc.query("select id as payment_id from ledger", first);
                    }
                }
                """;
        assertThat(RuleTests.lines(new JdbcBeanPropertyMappingRule(), source)).containsExactlyInAnyOrder(13, 19);
    }

    @Test
    public void followsResultSetAliasesAndPropagatesKeysThroughPrivateHelpersPerInvocation() {
        String source = """
                class Ledger {
                    JdbcTemplate jdbc;
                    public void query() {
                        jdbc.query("select id as payment from t", (rs, row) -> read(rs, "payment"));
                        jdbc.query("select id as payment from t", (rs, row) -> read(rs, "invoice"));
                        jdbc.query("select id, name from t", (rs, row) -> column(rs, 2));
                        jdbc.query("select id from t", (rs, row) -> column(rs, 2));
                    }
                    private int read(ResultSet row, String name) {
                        ResultSet alias = row;
                        return mapped(name, alias);
                    }
                    private int mapped(String name, ResultSet input) { return input.getInt(name); }
                    private Object column(ResultSet row, int column) { return row.getObject(column); }
                }
                """;
        assertThat(RuleTests.lines(new ResultSetColumnLabelRule(), source)).containsExactly(5);
        assertThat(RuleTests.lines(new ResultSetColumnIndexRule(), source)).containsExactly(7);
    }

    @Test
    public void cursorChangesOtherReceiversAndAmbiguousHelpersAreNotEvidence() {
        String source = """
                class Reader {
                    ResultSet other;
                    public void read(Statement stmt, boolean retry) {
                        try (ResultSet rs = stmt.executeQuery("select id from t")) {
                            ResultSet same = rs;
                            same.getInt(2);
                            ResultSet changed = rs;
                            if (retry) { changed = other; }
                            changed.getInt(3);
                            inspect(rs);
                            virtual(rs);
                        }
                    }
                    private void inspect(ResultSet input) {
                        other.getInt(9);
                        if (input.next()) { inspect(input); }
                        input.getInt(3);
                    }
                    public void virtual(ResultSet input) { input.getInt(4); }
                }
                """;
        assertThat(RuleTests.lines(new ResultSetColumnIndexRule(), source)).containsExactlyInAnyOrder(6, 17);
    }

    @Test
    public void tableAliasesDisambiguateColumnTypesAcrossJoinsAndQualifiedWildcards() {
        ScanContext context = EnterpriseSamples.sample("""
                @@src/main/java/Ledger.java
                class Ledger {
                    JdbcTemplate jdbc;
                    public void read() {
                        jdbc.query("select b.value as amount, a.value as day from bills b join audits a on a.id=b.id",
                                (rs, row) -> rs.getDate("amount"));
                        jdbc.query("select b.value, a.value from bills as b left join audits as a on a.id=b.id",
                                (rs, row) -> rs.getLong(2));
                        jdbc.query("select a.value as day from bills b join audits a on a.id=b.id",
                                (rs, row) -> rs.getDate("day"));
                        jdbc.query("select value from bills b join audits a on a.id=b.id",
                                (rs, row) -> rs.getLong(1));
                        jdbc.query("select a.* from bills b join audits a on a.id=b.id", (rs, row) -> rs.getObject(3));
                        jdbc.query("select b.value from (select value from audits) b", (rs, row) -> rs.getLong(1));
                        jdbc.query("select a.value from audits a union all select b.value from bills b",
                                (rs, row) -> rs.getLong(1));
                    }
                }
                @@src/main/resources/db/migration/V1__ledger.sql
                create table bills (id bigint primary key, value decimal(18, 2));
                create table audits (id bigint primary key, value date);
                """);
        assertThat(new JdbcColumnTypeMismatchRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(5, 7);
        assertThat(new ResultSetColumnIndexRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(12);
        assertThat(new JdbcLossyConversionRule().checkContext(context)).isEmpty();
    }

    @Test
    public void outerCastsOverrideColumnTypeAndPreserveAggregateNullability() {
        ScanContext context = EnterpriseSamples.sample("""
                @@src/main/java/Reading.java
                class Reading {
                    JdbcTemplate jdbc;
                    public void read() {
                        jdbc.query("select cast(raw as decimal(19, 3)) as amount from tx", (rs, row) -> rs.getDouble("amount"));
                        jdbc.query("select raw::timestamp(6) with time zone as at from tx",
                                (rs, row) -> rs.getObject(1, LocalDateTime.class));
                        jdbc.query("select cast(raw as date) from tx", (rs, row) -> rs.getInt(1));
                        jdbc.query("select raw::numeric(18, 2) from tx", (rs, row) -> rs.getBigDecimal(1));
                        jdbc.query("select raw + other::numeric(19, 3) from tx", (rs, row) -> rs.getLong(1));
                        jdbc.query("select cast(raw as varchar) from tx", (rs, row) -> rs.getDate(1));
                        int unsafe = jdbc.queryForObject("select cast(max(id) as integer) from tx", Integer.class);
                        int next = jdbc.queryForObject("select (max(id))::int from tx", Integer.class);
                        int safe = jdbc.queryForObject("select coalesce(max(id)::int, 0) from tx", Integer.class);
                    }
                }
                @@src/main/resources/db/migration/V1__tx.sql
                create table tx (id int, raw numeric(19, 3), other numeric(19, 3));
                """);
        assertThat(new JdbcLossyConversionRule().checkContext(context)).extracting(Violation::line).containsExactly(4, 6);
        assertThat(new JdbcColumnTypeMismatchRule().checkContext(context)).extracting(Violation::line).containsExactly(7);
        assertThat(new NullableAggregateUnboxingRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(11, 12);
    }
}
