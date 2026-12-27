package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.PostgresDistinctOrderRule;
import ru.akvine.zond.rules.logical.PostgresUngroupedColumnRule;
import ru.akvine.zond.rules.logical.SetOperationProjectionWidthRule;
import ru.akvine.zond.rules.logical.SubqueryProjectionWidthRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class SelectShapePrecisionTest {
    private static final String CONFIG = "src/main/resources/application.properties";
    private static final String POSTGRES = "spring.datasource.url=jdbc:postgresql://localhost/app";
    private static final String V1 = "src/main/resources/db/migration/V1__schema.sql";
    private static final String V2 = "src/main/resources/db/migration/V2__tables.sql";
    private static final String DDL = """
            CREATE TABLE shops (
                id int PRIMARY KEY,
                revenue int NOT NULL,
                address text,
                shop_key int NOT NULL UNIQUE
            );
            CREATE TABLE receipts (
                id int PRIMARY KEY,
                shop_id int REFERENCES shops(id),
                total int NOT NULL,
                year_no int NOT NULL
            );
            CREATE TABLE links (
                from_id int,
                to_id int,
                kind int NOT NULL,
                CONSTRAINT pk_links PRIMARY KEY (from_id, to_id)
            );
            """;
    private static final String DAO = """
            import java.sql.*;

            class Report {
                public boolean read(Connection connection) throws SQLException {
                    String statement = "%s";
                    try (PreparedStatement query = connection.prepareStatement(statement);
                         ResultSet rows = query.executeQuery()) {
                        return rows.next();
                    }
                }
            }
            """;

    @TempDir
    public Path folder;

    private ProjectFixture project(String sql) {
        return new ProjectFixture(folder)
                .write(V1, DDL)
                .write(CONFIG, POSTGRES)
                .source("src/main/java/Report.java", DAO.formatted(sql.replace("\"", "\\\"")));
    }

    @Test
    public void distinctOnMayReorderTheKeysButCannotInterleaveAnotherExpression() {
        PostgresDistinctOrderRule rule = new PostgresDistinctOrderRule();
        String sql = "SELECT DISTINCT ON (shop_id,year_no) shop_id AS owner,year_no,id FROM receipts ORDER BY ";
        assertThat(project(sql + "year_no DESC,owner,id").check(rule)).isEmpty();
        assertThat(project(sql + "year_no").check(rule)).isEmpty();
        assertThat(project(sql + "year_no,id,owner").check(rule)).hasSize(1);
        assertThat(project(sql + "1, 2 DESC, 3").check(rule)).isEmpty();
        assertThat(project(sql + "2, 3, 1").check(rule)).hasSize(1);
        assertThat(project(sql + "2, 3, 1").write(CONFIG, "spring.datasource.url=jdbc:h2:mem:app")
                .check(rule)).isEmpty();
    }

    @Test
    public void groupingNeedsTheWholePrimaryKeyEvenWhenUniqueIsNotNull() {
        PostgresUngroupedColumnRule rule = new PostgresUngroupedColumnRule();
        String sql = "SELECT kind,count(*) FROM links GROUP BY ";
        assertThat(project(sql + "from_id").check(rule)).hasSize(1);
        assertThat(project(sql + "from_id,to_id").check(rule)).isEmpty();
        assertThat(project(sql + "from_id,to_id").write(V2, "ALTER TABLE links DROP CONSTRAINT pk_links;")
                .check(rule)).hasSize(1);
        assertThat(project(sql + "from_id,link_id").write(V2, "ALTER TABLE links RENAME COLUMN to_id TO link_id;")
                .check(rule)).isEmpty();
        assertThat(project("SELECT address,COUNT(*) FROM shops GROUP BY shop_key").check(rule)).hasSize(1);
        assertThat(project("SELECT address,COUNT(*) FROM shops GROUP BY id").check(rule)).isEmpty();
        assertThat(project("SELECT *,COUNT(*) FROM shops GROUP BY shop_key").check(rule)).hasSize(1);
        assertThat(project("SELECT *,COUNT(*) FROM shops GROUP BY id").check(rule)).isEmpty();
    }

    @Test
    public void alterPrimaryKeyTakesEffectOnNextStatement() {
        PostgresUngroupedColumnRule rule = new PostgresUngroupedColumnRule();
        String sql = "SELECT kind,count(*) FROM links GROUP BY from_id,to_id;\n";
        ProjectFixture fixture = new ProjectFixture(folder).write(CONFIG, POSTGRES).write(V1,
                "CREATE TABLE links(from_id int,to_id int,kind int);\n" + sql
                        + "ALTER TABLE links ADD CONSTRAINT pk_links PRIMARY KEY (from_id,to_id);\n" + sql
                        + "ALTER TABLE links DROP CONSTRAINT pk_links;\n" + sql);
        assertThat(fixture.lines(rule)).containsExactly("V1__schema.sql:2", "V1__schema.sql:6");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT shop_id,year_no,sum(total) FROM receipts GROUP BY 1",
            "SELECT shop_id,sum(total) FROM receipts GROUP BY shop_id HAVING total>10",
            "SELECT shop_id,sum(total) FROM receipts GROUP BY shop_id ORDER BY total",
            "SELECT year_no+1,sum(total) FROM receipts GROUP BY shop_id",
            "SELECT shop_id,count(*) FROM receipts"
    })
    public void rejectsUngroupedColumnWhenPostgresIsKnown(String sql) {
        PostgresUngroupedColumnRule rule = new PostgresUngroupedColumnRule();
        assertThat(project(sql).check(rule)).hasSize(1);
        assertThat(project(sql).write(CONFIG, "spring.datasource.url=jdbc:sqlite:tmp").check(rule)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT shop_id, sum(total) FILTER (WHERE year_no=2026) FROM receipts GROUP BY shop_id",
            "SELECT shop_id AS owner, sum(total) AS amount FROM receipts GROUP BY owner ORDER BY amount",
            "SELECT s.id, s.revenue, sum(r.total) FROM shops s JOIN receipts r ON s.id=r.shop_id GROUP BY s.id",
            "SELECT shop_id,year_no,sum(total) FROM receipts GROUP BY 1,2",
            "SELECT year_no+1,COUNT(*) FROM receipts GROUP BY year_no+1",
            "SELECT s.id,(SELECT count(*) FROM receipts r WHERE r.shop_id=s.id) FROM shops s",
            "SELECT sum(total) OVER (PARTITION BY shop_id),year_no FROM receipts",
            "SELECT shop_id,year_no FROM receipts GROUP BY ROLLUP(shop_id,year_no)",
            "SELECT string_agg(address,',' ORDER BY id) FROM shops"
    })
    public void respectsAggregationBoundariesAndAliases(String sql) {
        assertThat(project(sql).check(new PostgresUngroupedColumnRule())).isEmpty();
    }

    @Test
    public void checksBothSidesOfCompoundQueriesWithoutGuessingUnknownStars() {
        SetOperationProjectionWidthRule rule = new SetOperationProjectionWidthRule();
        String lead = "SELECT id, revenue FROM shops ";
        for (String op : new String[]{"union", "union all", "except", "intersect"}) {
            assertThat(project(lead + op + " SELECT id FROM receipts").check(rule)).hasSize(1);
            assertThat(project(lead + op + " SELECT id,coalesce(total,0) FROM receipts").check(rule)).isEmpty();
        }
        assertThat(project("(SELECT id FROM shops) UNION (SELECT id,total FROM receipts)").check(rule)).hasSize(1);
        assertThat(project("SELECT * FROM shops UNION SELECT * FROM links").check(rule)).hasSize(1);
        assertThat(project("SELECT * FROM shops UNION SELECT * FROM receipts").check(rule)).isEmpty();
        assertThat(project("SELECT * FROM other_table UNION SELECT * FROM links").check(rule)).isEmpty();
        assertThat(project("SELECT 'id,name' UNION SELECT 'total'").check(rule)).isEmpty();
        assertThat(project("SELECT id FROM shops WHERE id IN (SELECT id FROM receipts) UNION SELECT id FROM links")
                .check(rule)).isEmpty();
    }

    @Test
    public void comparesTupleAndScalarWidthsButSkipsExistenceAndDerivedTables() {
        SubqueryProjectionWidthRule rule = new SubqueryProjectionWidthRule();
        String pair = "(SELECT from_id,to_id FROM links)";
        assertThat(project("SELECT id FROM shops WHERE id IN " + pair).check(rule)).hasSize(1);
        assertThat(project("SELECT id FROM shops WHERE id = ANY " + pair).check(rule)).hasSize(1);
        assertThat(project("SELECT id FROM shops WHERE (id,shop_key) IN " + pair).check(rule)).isEmpty();
        assertThat(project("SELECT id FROM shops WHERE (id,shop_key) IN (SELECT id FROM receipts)").check(rule))
                .hasSize(1);
        assertThat(project("SELECT id FROM shops WHERE EXISTS " + pair).check(rule)).isEmpty();
        assertThat(project("SELECT id," + pair + " FROM shops").check(rule)).hasSize(1);
        assertThat(project("SELECT l.from_id FROM " + pair + " l").check(rule)).isEmpty();
    }

    @Test
    public void resolvesFunctionArgumentsAndDoesNotCompareNestedSelectWithOuterUnion() {
        PostgresDistinctOrderRule rule = new PostgresDistinctOrderRule();
        String sql = "SELECT DISTINCT ON (ABS(total)) id FROM receipts r ORDER BY ";
        assertThat(project(sql + "ABS(r.total),id").check(rule)).isEmpty();
        assertThat(project(sql + "ABS(r.id),total").check(rule)).hasSize(1);
        String query = "SELECT DISTINCT ON (lower(address::text)) id FROM shops ORDER BY id";
        assertThat(project(query).check(rule)).hasSize(1);
        assertThat(project("SELECT 1,(SELECT 2) UNION ALL SELECT 2,3")
                .check(new SetOperationProjectionWidthRule())).isEmpty();
        assertThat(project("SELECT shop_id, regr_slope(total,year_no) FROM receipts GROUP BY shop_id")
                .check(new PostgresUngroupedColumnRule())).isEmpty();
    }
}
