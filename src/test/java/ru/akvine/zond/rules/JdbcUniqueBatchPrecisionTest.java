package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DuplicateJdbcInsertKeyRule;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class JdbcUniqueBatchPrecisionTest {
    private static final String SCHEMA = "create table receipt(shop int, id int, total int, primary key(shop, id));";
    private static final String INSERT = "insert into receipt (shop, id, total) values (?, ?, ?)";
    private static final String DAO = """
            import java.sql.*;
            import java.util.*;
            import org.springframework.jdbc.core.JdbcTemplate;
            import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
            class ReceiptDao {
                JdbcTemplate jdbc;
                NamedParameterJdbcTemplate named;
                static final String SQL = "%s";
                public void write(Connection conn) throws SQLException {
                    %s
                }
            }
            """;
    private static final String BATCH = """
            try (PreparedStatement ps = conn.prepareStatement(SQL)) {
                ps.setInt(1, 1);
                ps.setInt(2, 20);
                ps.setInt(3, 35);
                ps.addBatch();
                PreparedStatement next = ps;
                next.setInt(3, 12);
                next.addBatch();
                next.executeBatch();
            }
            """;

    @TempDir
    public Path folder;

    @Test
    public void recognizesReusedCompositeKeyOnlyWhenTheBatchRuns() {
        assertThat(scan(SCHEMA, INSERT, BATCH)).hasSize(1);
        assertThat(scan(SCHEMA, INSERT, BATCH.replace("next.executeBatch();", ""))).isEmpty();
        assertThat(scan(SCHEMA, INSERT, BATCH.replace("next.executeBatch();", "next.clearBatch(); next.executeBatch();")))
                .isEmpty();
        assertThat(scan(SCHEMA, INSERT, BATCH.replace("next.addBatch();", "next.setInt(2, 21); next.addBatch();")))
                .isEmpty();
        assertThat(scan(SCHEMA, INSERT, BATCH.replace("next.addBatch();", "prepare(next); next.addBatch();"))).isEmpty();
    }

    @Test
    public void ignoresNonUniqueForeignKeysUpsertsAndDifferentTables() {
        assertThat(scan("create table receipt(shop int, id int, total int);", INSERT, BATCH)).isEmpty();
        assertThat(scan(SCHEMA, INSERT + " on conflict (shop, id) do nothing", BATCH)).isEmpty();
        assertThat(scan(SCHEMA, INSERT + " on duplicate key update total = values(total)", BATCH)).isEmpty();
        assertThat(scan(SCHEMA.replace("receipt", "other"), INSERT, BATCH)).isEmpty();
        assertThat(scan(SCHEMA, INSERT.replace("(shop, id, total)", "(shop, other, total)"), BATCH)).isEmpty();
    }

    @Test
    public void crossChecksNamedRowsUsingTheCaseOfEachParameter() {
        String sql = "insert into receipt (total, shop, id) values (:value, :shopId, :receiptId)";
        String rows = """
                named.batchUpdate(SQL, new Map[]{
                    Map.of("shopId",2,"receiptId",71,"value",55),
                    Map.of("shopId",2,"receiptId",71,"value",60)
                });
                """;
        assertThat(scan(SCHEMA, sql, rows)).hasSize(1);
        assertThat(scan(SCHEMA, sql, rows.replace("71,\"value\",60", "72,\"value\",60"))).isEmpty();
    }

    @Test
    public void handlesUniqueIndexesNullsAndLaterMigrations() {
        String table = "create table receipt(shop int, id int, total int);";
        String unique = " create unique index idx_receipt on receipt(id);";
        String rows = "jdbc.batchUpdate(SQL, List.of(new Object[]{2,7,10}, new Object[]{4,7,40}));";
        assertThat(scan(table + unique, INSERT, rows)).hasSize(1);
        assertThat(scan(table + unique, INSERT, rows.replace(",7,", ",null,"))).isEmpty();
        assertThat(scan(table + unique.replace(";", " where shop > 2;"), INSERT, rows)).isEmpty();
        assertThat(scan(table + unique.replace("unique ", ""), INSERT, rows)).isEmpty();
        assertThat(scan(table + unique + " drop index idx_receipt;", INSERT, rows)).isEmpty();
    }

    private List<Violation> scan(String ddl, String sql, String body) {
        return new ProjectFixture(folder)
                .write("src/main/resources/db/migration/V1__init.sql", ddl)
                .source("ReceiptDao.java", DAO.formatted(sql, body))
                .check(new DuplicateJdbcInsertKeyRule());
    }

    @Test
    public void checksBatchWhenTheCallerConsumesUpdateCounts() {
        for (String action : List.of("int[] result = next.executeBatch();", "long[] result = next.executeLargeBatch();",
                "int[] result; result = next.executeBatch();", "recordCounts(next.executeBatch());")) {
            assertThat(scan(SCHEMA, INSERT, BATCH.replace("next.executeBatch();", action))).as(action).hasSize(1);
        }
        assertThat(scan(SCHEMA, INSERT, BATCH.replace("next.executeBatch();",
                "if (false) { next.executeBatch(); }"))).isEmpty();
        assertThat(scan(SCHEMA, INSERT, BATCH.replace("next.executeBatch();",
                "Supplier<int[]> later = () -> next.executeBatch();"))).isEmpty();
    }

    @Test
    public void separatesLiteralColumnsFromBindPositionsAndUnknownDefaults() {
        String rows = "jdbc.batchUpdate(SQL, List.of(new Object[]{7,10}, new Object[]{7,40}));";
        String fixed = "insert into receipt (shop, id, total) values (12, ?, ?)";
        assertThat(scan(SCHEMA, fixed, rows)).hasSize(1);
        assertThat(scan(SCHEMA, fixed, rows.replace("7,40", "8,40"))).isEmpty();
        assertThat(scan(SCHEMA, fixed.replace("12", "default"), rows)).isEmpty();
        assertThat(scan(SCHEMA, fixed.replace("12", "null"), rows)).isEmpty();
        assertThat(scan(SCHEMA, fixed.replace("12", "nextval('shop_id')"), rows)).isEmpty();
        String labels = SCHEMA.replace("shop int", "shop varchar(10)");
        assertThat(scan(labels, fixed.replace("12", "'?'"), rows)).hasSize(1);
        assertThat(scan(labels, fixed.replace("12", "'x,y'"), rows)).hasSize(1);
        assertThat(scan(labels, fixed.replace("12", "'x,y'"), rows.replace("7,40", "8,40"))).isEmpty();
    }

    @Test
    public void distinguishesArrayRebindingFromMutation() {
        String input = """
                List<Object[]> rows = new ArrayList<>();
                Object[] values = new Object[]{2,7,10};
                rows.add(values);
                values = new Object[]{2,7,40};
                rows.add(values);
                jdbc.batchUpdate(SQL, rows);
                """;
        assertThat(scan(SCHEMA, INSERT, input)).hasSize(1);
        assertThat(scan(SCHEMA, INSERT, input.replace("2,7,40", "2,8,40"))).isEmpty();
        assertThat(scan(SCHEMA, INSERT, input.replace("jdbc.batchUpdate", "values[1] = 8; jdbc.batchUpdate"))).isEmpty();
        assertThat(scan(SCHEMA, INSERT, input.replace("jdbc.batchUpdate", "change(values); jdbc.batchUpdate"))).isEmpty();
    }

    @Test
    public void resolvesParameterPositionsWithALocalCounter() {
        String input = BATCH.replace("ps.setInt(1", "int index = 1; ps.setInt(index++")
                .replace("ps.setInt(2", "ps.setInt(index++").replace("ps.setInt(3", "ps.setInt(index");
        assertThat(scan(SCHEMA, INSERT, input)).hasSize(1);
        assertThat(scan(SCHEMA, INSERT, input.replace("next.setInt(3, 12);", "next.setInt(2, 12);"))).isEmpty();
    }

    @Test
    public void verifiesConstantKeyComponentsAgainstJdbc() throws SQLException {
        String sql = "insert into receipt (shop,id,total) values (4,?,?)";
        String records = "jdbc.batchUpdate(SQL, List.of(new Object[]{10,20}, new Object[]{%d,40}));";
        for (int id : List.of(10, 11)) {
            try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:")) {
                JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                jdbc.execute(SCHEMA);
                boolean duplicate = false;
                try {
                    jdbc.batchUpdate(sql, List.of(new Object[]{10, 20}, new Object[]{id, 40}));
                } catch (DuplicateKeyException conflict) {
                    duplicate = true;
                }
                assertThat(duplicate).isEqualTo(id == 10);
                assertThat(scan(SCHEMA, sql, records.formatted(id))).hasSize(duplicate ? 1 : 0);
            }
        }
    }
}
