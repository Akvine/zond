package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.JoinedParentTotalRule;
import ru.akvine.zond.rules.logical.NullableSqlNotInRule;
import ru.akvine.zond.rules.logical.OuterJoinMissingCountRule;
import ru.akvine.zond.rules.logical.OuterJoinRejectedRowRule;
import ru.akvine.zond.rules.logical.ScalarSelectCardinalityRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class SelectJoinPrecisionTest {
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

    private static final String OUTER = " FROM shops s LEFT JOIN receipts r ON s.id=r.shop_id";

    @Test
    public void countsTheNullExtendedRowOnlyForUnconditionalCount() {
        OuterJoinMissingCountRule rule = new OuterJoinMissingCountRule();
        String query = "SELECT s.id, COUNT(%s)" + OUTER + " GROUP BY s.id";
        assertThat(project(query.formatted("*")).check(rule)).hasSize(1);
        assertThat(project(query.formatted("s.id")).check(rule)).hasSize(1);
        assertThat(project(query.formatted("1")).check(rule)).hasSize(1);
        assertThat(project(query.formatted("s.address")).check(rule)).isEmpty();
        assertThat(project(query.formatted("r.id")).check(rule)).isEmpty();
        assertThat(project(query.formatted("DISTINCT s.id")).check(rule)).isEmpty();
        assertThat(project(query.formatted("*").replace("GROUP BY", "WHERE r.id IS NULL GROUP BY"))
                .check(rule)).isEmpty();
        assertThat(project(query.formatted("*").replace(") FROM", ") FILTER (WHERE r.total>0) FROM"))
                .check(rule)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "r.total>100", "(r.total>10 OR r.year_no=2024)", "r.year_no in (2014,2023)",
            "r.year_no between 2020 and 2024", "r.total::bigint>=10", "0<r.total",
            "(s.revenue>100 or s.address is null) and r.year_no=2026"
    })
    public void rejectsOnlyRowsThatCannotPassWithMissingRightSide(String predicate) {
        OuterJoinRejectedRowRule rule = new OuterJoinRejectedRowRule();
        String sql = "SELECT s.id" + OUTER;
        assertThat(project(sql + " WHERE " + predicate).check(rule)).hasSize(1);
        assertThat(project(sql + " AND (" + predicate + ")").check(rule)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "r.id IS NULL", "r.id IS NOT NULL", "coalesce(r.total,1)>0",
            "r.total>0 OR s.revenue>0", "(r.total>0 OR r.id IS NULL) AND s.id>0",
            "r.total IS DISTINCT FROM 1", "CASE WHEN r.id IS NULL THEN 1 ELSE r.total END>0",
            "s.id IN (SELECT r.shop_id FROM receipts r WHERE r.total>0)",
            "s.id=1 OR (s.revenue>5 AND r.total>10)", "r.total>10 IS NOT TRUE"
    })
    public void honorsNullTolerantCasesAndExplicitAntiJoin(String predicate) {
        String sql = "SELECT s.id" + OUTER + " WHERE " + predicate;
        assertThat(project(sql).check(new OuterJoinRejectedRowRule())).isEmpty();
    }

    @Test
    public void laterInnerJoinCanMakePreviousLeftJoinMandatory() {
        OuterJoinRejectedRowRule rule = new OuterJoinRejectedRowRule();
        String sql = "SELECT s.id" + OUTER + " JOIN links l ON l.to_id=r.id";
        assertThat(project(sql).check(rule)).hasSize(1);
        assertThat(project(sql.replace("JOIN links", "LEFT JOIN links")).check(rule)).isEmpty();
        assertThat(project(sql.replace("l.to_id=r.id", "l.to_id=s.id")).check(rule)).isEmpty();
    }

    @Test
    public void requiresADeclaredNonUniqueForeignKeyForRepeatedParentTotal() {
        JoinedParentTotalRule rule = new JoinedParentTotalRule();
        String sql = "SELECT SUM(s.revenue)" + OUTER;
        assertThat(project(sql).check(rule)).hasSize(1);
        assertThat(project(sql.replace("s.revenue", "r.total")).check(rule)).isEmpty();
        assertThat(project(sql.replace("s.revenue", "DISTINCT s.revenue")).check(rule)).isEmpty();
        assertThat(project(sql + " AND r.id=1").check(rule)).isEmpty();
        assertThat(project(sql + " GROUP BY r.id").check(rule)).isEmpty();
        assertThat(project(sql).write(V1, DDL.replace(" REFERENCES shops(id)", "")).check(rule)).isEmpty();
        assertThat(project(sql).write(V2, "ALTER TABLE receipts ADD CONSTRAINT uq UNIQUE (shop_id);")
                .check(rule)).isEmpty();
    }

    @Test
    public void resolvesCardinalityAgainstEachMigrationAtExecutionTime() {
        String query = "SELECT SUM(s.revenue)" + OUTER + ";\n";
        String migration = query + "ALTER TABLE receipts ADD CONSTRAINT uq UNIQUE (shop_id);\n"
                + query + "ALTER TABLE receipts DROP CONSTRAINT uq;\n" + query;
        ProjectFixture fixture = new ProjectFixture(folder).write(V1, DDL).write(V2, migration);
        assertThat(fixture.lines(new JoinedParentTotalRule())).containsExactly("V2__tables.sql:1", "V2__tables.sql:5");
    }

    @Test
    public void checksNotInForLiteralAndNullableProjectColumnIncludingOuterJoins() {
        NullableSqlNotInRule rule = new NullableSqlNotInRule();
        String prefix = "SELECT id FROM shops WHERE id NOT IN ";
        assertThat(project(prefix + "(1,null)").check(rule)).hasSize(1);
        assertThat(project(prefix + "(1,2)").check(rule)).isEmpty();
        assertThat(project(prefix + "(SELECT shop_id FROM receipts)").check(rule)).hasSize(1);
        assertThat(project(prefix + "(SELECT shop_id FROM receipts WHERE shop_id IS NOT NULL OR total>1)")
                .check(rule)).hasSize(1);
        assertThat(project(prefix + "(SELECT shop_id FROM receipts WHERE shop_id IS NOT NULL AND total>1)")
                .check(rule)).isEmpty();
        assertThat(project(prefix + "(SELECT shop_id FROM receipts WHERE shop_id>0)").check(rule)).isEmpty();
        assertThat(project(prefix + "(SELECT r.id" + OUTER + ")").check(rule)).hasSize(1);
        assertThat(project(prefix + "(SELECT r.id" + OUTER + " WHERE r.id IS NOT NULL)").check(rule)).isEmpty();
        assertThat(project(prefix + "(SELECT id FROM receipts)").check(rule)).isEmpty();
        assertThat(project(prefix + "(SELECT shop_id FROM receipts)")
                .write(V2, "ALTER TABLE receipts ALTER COLUMN shop_id SET NOT NULL;").check(rule)).isEmpty();
    }

    @Test
    public void respectsCompositeKeyAndDistinctValueWhenComparingCardinality() {
        ScalarSelectCardinalityRule rule = new ScalarSelectCardinalityRule();
        String head = "SELECT s.id, (SELECT kind FROM links l WHERE l.from_id=s.id";
        String tail = ") FROM shops s";
        assertThat(project(head + tail).check(rule)).hasSize(1);
        assertThat(project(head + " AND l.to_id=s.shop_key" + tail).check(rule)).isEmpty();
        assertThat(project(head + " ORDER BY kind FETCH FIRST ROW ONLY" + tail).check(rule)).isEmpty();
        assertThat(project(head + " LIMIT 1" + tail).check(rule)).isEmpty();
        assertThat(project(head.replace("kind", "MAX(kind)") + tail).check(rule)).isEmpty();
        assertThat(project(head.replace("kind", "DISTINCT l.from_id") + tail).check(rule)).isEmpty();
        assertThat(project(head.replace("links l", "other.links l").replace("kind", "COUNT(*)") + tail)
                .check(rule)).isEmpty();
        assertThat(project("WITH links AS (SELECT 1 AS kind) SELECT (SELECT kind FROM links)").check(rule))
                .isEmpty();
    }

    @Test
    public void respectsCastsAndAlternativeNullTests() {
        NullableSqlNotInRule notIn = new NullableSqlNotInRule();
        String prefix = "SELECT id FROM shops WHERE id NOT IN ";
        assertThat(project(prefix + "(1, NULL::int)").check(notIn)).hasSize(1);
        assertThat(project(prefix + "(SELECT shop_id FROM receipts WHERE NOT (shop_id IS NULL))")
                .check(notIn)).isEmpty();
        assertThat(project(prefix + "(SELECT shop_id FROM receipts WHERE shop_id IS DISTINCT FROM NULL)")
                .check(notIn)).isEmpty();
        assertThat(project(prefix + "(SELECT shop_id FROM receipts WHERE NOT (shop_id IS NOT NULL))")
                .check(notIn)).hasSize(1);
        assertThat(project("SELECT s.id" + OUTER + " WHERE CAST(r.id AS bigint)>5")
                .check(new OuterJoinRejectedRowRule())).hasSize(1);
        assertThat(project("SELECT s.id" + OUTER + " WHERE CAST(coalesce(r.total,1) AS int)>0")
                .check(new OuterJoinRejectedRowRule())).isEmpty();
    }

    @Test
    public void scalarCanUseExternalCastOrBeSkippedByUnreachableProjection() {
        ScalarSelectCardinalityRule rule = new ScalarSelectCardinalityRule();
        assertThat(project("SELECT (SELECT total FROM receipts r WHERE r.id=s.id::int AND r.year_no=1) FROM shops s")
                .check(rule)).isEmpty();
        String sql = "SELECT (SELECT MAX(total) FROM receipts GROUP BY year_no) FROM shops";
        assertThat(project(sql).check(rule)).hasSize(1);
        assertThat(project(sql + " WHERE 3=4").check(rule)).isEmpty();
    }

    @Test
    public void ordinaryReplacementIndexNoLongerProvesScalarLookup() {
        String change = "UPDATE receipts r SET total=(SELECT s.revenue FROM shops s WHERE s.address=r.year_no);\n";
        String migration = "CREATE UNIQUE INDEX uq_shop ON shops(address);\n" + change
                + "DROP INDEX uq_shop;\nCREATE INDEX uq_shop ON shops(address,shop_key);\n" + change;
        ProjectFixture fixture = new ProjectFixture(folder)
                .write(V1, DDL.replace("address text", "address integer")).write(V2, migration);
        assertThat(fixture.lines(new ScalarSelectCardinalityRule())).containsExactly("V2__tables.sql:5");
    }

    @ParameterizedTest
    @ValueSource(strings = {"lower(r.label)='ready'", "upper(trim(r.label))='NEW'", "length(r.label)>3",
            "abs(r.total)>1", "r.total+2=10", "not (r.total=100)", "r.total=1 or r.total=2"})
    public void propagatesMissingRowsThroughStrictExpressionsInSqlAndJpql(String expression) {
        OuterJoinRejectedRowRule rule = new OuterJoinRejectedRowRule();
        String on = "select s from Shop s left join s.receipts r";
        String code = """
                interface Reports {
                    @Query("%s where %s") List<Shop> filtered();
                    @Query("%s on %s") List<Shop> joined();
                    @Query("from Shop s left join s.receipts r where %s") List<Shop> implicit();
                    @Query("%s where (%s) or r.id is null") List<Shop> allowed();
                }
                """.formatted(on, expression, on, expression, expression, on, expression);
        assertThat(new ProjectFixture(folder).source("Reports.java", code).lines(rule))
                .containsExactly("Reports.java:2", "Reports.java:4");
    }

    @Test
    public void nullTolerantPredicatesCanKeepRowsWithoutAMatch() {
        OuterJoinRejectedRowRule rule = new OuterJoinRejectedRowRule();
        String base = "select s.id" + OUTER + " where ";
        for (String expression : new String[]{"coalesce(r.total,1)+2=3", "not (r.total=1 and s.id=2)",
                "s.id in (r.id,1)", "r.total+2=3 or r.id is null", "length(coalesce(r.note,'x'))>0"}) {
            assertThat(project(base + expression).check(rule)).as(expression).isEmpty();
        }
    }
}
