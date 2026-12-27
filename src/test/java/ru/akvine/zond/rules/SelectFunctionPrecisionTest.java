package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.CountConstantCaseRule;
import ru.akvine.zond.rules.logical.LastValueDefaultFrameRule;
import ru.akvine.zond.rules.logical.SqlInvalidAggregateScopeRule;
import ru.akvine.zond.rules.logical.SqlInvalidWindowScopeRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class SelectFunctionPrecisionTest {
    private static final String CONFIG = "src/main/resources/application.properties";
    private static final String POSTGRES = "spring.datasource.url=jdbc:postgresql://localhost/app";
    private static final String V1 = "src/main/resources/db/migration/V1__schema.sql";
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

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT id FROM receipts WHERE sum(total)>10",
            "SELECT count(*) FROM receipts GROUP BY max(year_no)",
            "SELECT min(count(*)) FROM receipts",
            "SELECT s.id FROM shops s JOIN receipts r ON s.id=max(r.shop_id)",
            "SELECT count(*) FILTER(WHERE sum(total)>10) FROM receipts"
    })
    public void reportsMistakesAtThisQueryLevelOnly(String sql) {
        assertThat(project(sql).lines(new SqlInvalidAggregateScopeRule())).containsExactly("Report.java:6");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT id FROM receipts WHERE total>(SELECT avg(total) FROM receipts)",
            "SELECT sum(sum(total)) OVER (ORDER BY shop_id) FROM receipts GROUP BY shop_id",
            "SELECT coalesce(sum(total),0) FROM receipts HAVING max(total)>1",
            "SELECT id FROM receipts WHERE 'sum(total)>0' IS NOT NULL /* WHERE avg(id) */",
            "SELECT id FROM receipts WHERE id IN (SELECT max(shop_id) FROM receipts)",
            "SELECT count(*) FILTER (WHERE total>0) FROM receipts"
    })
    public void allowsScalarExpressionsSeparateBlocksAndAggregateWindow(String sql) {
        assertThat(project(sql).check(new SqlInvalidAggregateScopeRule())).isEmpty();
    }

    @Test
    public void jpqlProjectionAndNativeQueryAreBothAnalyzed() {
        String source = """
                interface BookingDao {
                    @Query("select s.id from Shop s where count(s.receipts)>0")
                    List<Integer> ids();
                    @Query(value = "select count(case when total>0 then 1 else 0 end) from receipts", nativeQuery = true)
                    long countPositive();
                    @Query("select s.id from Shop s where s.id in (select r.shop.id from Receipt r group by r.shop.id having count(r)>0)")
                    List<Integer> shops();
                }
                """;
        ProjectFixture fixture = new ProjectFixture(folder).source("Bookings.java", source);
        assertThat(fixture.lines(new SqlInvalidAggregateScopeRule())).containsExactly("Bookings.java:2");
        assertThat(fixture.lines(new CountConstantCaseRule())).containsExactly("Bookings.java:4");
    }

    @Test
    public void windowMayBeSortedOrRankedInSeparateQuery() {
        SqlInvalidWindowScopeRule rule = new SqlInvalidWindowScopeRule();
        String rank = "row_number() over(partition by shop_id order by id)";
        assertThat(project("select id from receipts where " + rank + "=1").check(rule)).hasSize(1);
        assertThat(project("select id from receipts order by " + rank).check(rule)).isEmpty();
        assertThat(project("select avg(" + rank + ") from receipts").check(rule)).hasSize(1);
        assertThat(project("select avg(" + rank + ") over () from receipts").check(rule)).hasSize(1);
        assertThat(project("with r as (select id, " + rank + " as n from receipts) select id from r where n=1")
                .check(rule)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "case when total=7 then 0 else 1 end",
            "case when total=7 then 1 when total>7 then -1 else 0 end",
            "case year_no when 2026 then true else false end"
    })
    public void countsConstantsInAllBranchesIncludingZero(String expression) {
        assertThat(project("select count(" + expression + ") from receipts").check(new CountConstantCaseRule()))
                .hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "distinct case when total>0 then 1 else 0 end",
            "case when total>0 then 1 end",
            "case when total>0 then null else 1 end",
            "case when total>0 then 1 when total<0 then shop_id else 0 end",
            "case when total>0 then shop_id else 0 end",
            "case when total>0 then 1 else null end",
            "nullif(case when total>0 then 1 else 0 end,0)"
    })
    public void leavesNullableOrDistinctCasesAlone(String expression) {
        assertThat(project("select count(" + expression + ") from receipts").check(new CountConstantCaseRule()))
                .isEmpty();
    }

    @Test
    public void recognizesNamedWindowAndExplicitEndOfPartition() {
        LastValueDefaultFrameRule rule = new LastValueDefaultFrameRule();
        String base = "SELECT last_value(total) OVER w FROM receipts WINDOW w AS (PARTITION BY shop_id %s)";
        assertThat(project(base.formatted("ORDER BY id")).check(rule)).hasSize(1);
        assertThat(project(base.formatted("ORDER BY id ROWS UNBOUNDED PRECEDING")).check(rule)).hasSize(1);
        assertThat(project(base.formatted("ORDER BY id ROWS BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING"))
                .check(rule)).isEmpty();
        assertThat(project(base.formatted("ORDER BY id RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW"))
                .check(rule)).isEmpty();
        assertThat(project(base.formatted("")).check(rule)).isEmpty();
    }

    @Test
    public void readsBothDynamicAlternativesAtQueryExecution() {
        String source = """
                import java.sql.*;

                class DynamicDao {
                    public void build(Connection connection, boolean rows) throws SQLException {
                        String sql = "select shop_id from receipts";
                        if (rows) {
                            sql += " where count(*)>1";
                        } else {
                            sql += " group by shop_id having count(*)>1";
                        }
                        try (PreparedStatement query = connection.prepareStatement(sql)) {
                            query.execute();
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new SqlInvalidAggregateScopeRule(), source)).containsExactly(11);
        assertThat(RuleTests.lines(new SqlInvalidAggregateScopeRule(),
                source.replace("where count(*)>1", "where total>1"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.01", "'empty'", "CAST(0 AS INTEGER)", "0::numeric", "'?'"})
    public void distinguishesLiteralFromNullableParameter(String result) {
        CountConstantCaseRule rule = new CountConstantCaseRule();
        String sql = "SELECT COUNT(CASE WHEN total>0 THEN 1 ELSE %s END) FROM receipts";
        assertThat(project(sql.formatted(result)).check(rule)).hasSize(1);
        assertThat(project(sql.formatted("?")).check(rule)).isEmpty();
        assertThat(project(sql.formatted("CAST(? AS INTEGER)")).check(rule)).isEmpty();
    }

    @Test
    public void separateSelectAssignmentsDoNotInheritWhereFromPreviousStatement() {
        String mapper = """
                <mapper namespace="Warehouse">
                    <sql id="entry">
                        select @id = min(id) from stock where id &gt; 0
                        if @id is not null begin
                        select @next = min(id) from stock where id &gt; @id
                        end
                    </sql>
                    <select id="measure">
                        <include refid="entry"/>
                        select @next
                    </select>
                    <select id="invalid">
                        <include refid="entry"/>
                        select @price = id from stock where avg(amount) &gt; 0
                    </select>
                </mapper>
                """;
        ProjectFixture fixture = new ProjectFixture(folder)
                .write("src/main/resources/mybatis/WarehouseMapper.xml", mapper);
        assertThat(fixture.lines(new SqlInvalidAggregateScopeRule())).containsExactly("WarehouseMapper.xml:12");
    }
}
