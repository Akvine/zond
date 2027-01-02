package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.examples.DataCostExamples;
import ru.akvine.zond.rules.performance.MeasuredDatabaseCostRule;
import ru.akvine.zond.rules.support.ObservedQueryPlans;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MeasuredDatabaseCostTest {
    private static final String SQL = "select name from customer where category = 'a  b'";
    private static final String JAVA = """
            class Query {
                void read(JdbcTemplate jdbc) {
                    jdbc.queryForList("%s");
                }
            }
            """.formatted(SQL);
    private static final String STATS = "\"stats\":{\"calls\":100, \"total_exec_time\":90000}";
    private static final String PLAN = """
            "plan":[{"Plan":{"Node Type":"Nested Loop","Actual Loops":1, "Actual Rows":23, "Plans":[
            {"Node Type":"Seq Scan", "Filter":"hidden-value", "Actual Rows":5, "Actual Loops":200,
             "Rows Removed by Filter":600},
            {"Node Type":"Sort", "Sort Space Type":"Disk", "Sort Space Used":8192,
             "Actual Loops":1000, "Plan Rows":1, "Actual Rows":120}
            ]}}]
            """;

    @TempDir
    public Path folder;

    public String sample(String source, String sql, String data) {
        return """
                {"zondQueryPlans":"postgresql/1", "queries":[
                {"file":"%s","sha256":"%s",%s}]}
                """.formatted(source, ObservedQueryPlans.fingerprint(sql), data);
    }

    public List<Violation> scan(String sample) throws IOException {
        return RuleExampleRunner.check(new MeasuredDatabaseCostRule(),
                Map.of("plans.json", sample, "Query.java", JAVA), folder);
    }

    @Test
    public void nestedPlanReportsOneIssueOnTheQueryWithoutLiterals() throws IOException {
        List<Violation> findings = scan(sample("Query.java", SQL, PLAN + "," + STATS));
        assertThat(findings).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("120000", "8192", "1000 раз", "120 раз", "900 мс")
                    .doesNotContain("hidden-value", "customer", "a  b");
            assertThat(issue.line()).isEqualTo(3);
            assertThat(issue.evidence().origins()).singleElement().satisfies(site -> {
                assertThat(site.file()).isEqualTo(folder.resolve("plans.json"));
                assertThat(site.line()).isEqualTo(2);
            });
        });
    }

    @Test
    public void matchesSqlMigrationAndRespectsFileKind() throws IOException {
        Map<String, String> files = DataCostExamples.databasePlan().before();
        assertThat(RuleExampleRunner.check(new MeasuredDatabaseCostRule(), files, folder)).hasSize(1);
        Path plan = folder.resolve("plans.json");
        FileSystemTextFileLoader loader = new FileSystemTextFileLoader();
        assertThat(loader.read(plan, FileKind.SQL::equals).orElseThrow().type()).isEqualTo(TextFileType.QUERY_PLAN);
        assertThat(loader.read(plan, kind -> kind != FileKind.SQL)).isEmpty();
        assertThat(TextFileType.isCandidate(plan, FileKind.SQL::equals)).isTrue();
        Files.writeString(plan, "{\"zondQueryPlans\":\"other\"}");
        assertThat(loader.read(plan)).isEmpty();
    }

    @Test
    public void neverReusesMeasurementsForDifferentTextOrScope() throws IOException {
        assertThat(scan(sample("Query.java", SQL.replace("a  b", "a b"), PLAN))).isEmpty();
        assertThat(scan(sample("Another.java", SQL, PLAN))).isEmpty();
        assertThat(scan(sample("../" + folder.getFileName() + "/Query.java", SQL, PLAN))).isEmpty();
        assertThat(scan(sample("Query.java", SQL, "\"line\":4," + PLAN))).isEmpty();
        assertThat(scan(sample("Query.java", SQL, "\"file\":\"Query.java\"," + PLAN))).isEmpty();
        assertThat(scan(sample("Query.java", SQL + ";\r\n", "\"line\":3," + STATS))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"stats\":{\"calls\":20000,\"total_exec_time\":90000}",
            "\"stats\":{\"calls\":0,\"total_exec_time\":90000}",
            "\"stats\":{\"calls\":80,\"total_exec_time\":1e300}",
            "\"plan\":[{\"Plan\":{\"Node Type\":\"Seq Scan\",\"Plan Rows\":900000}}]",
            "\"plan\":{\"Plan\":{\"Node Type\":\"Seq Scan\",\"Actual Rows\":0,\"Actual Loops\":0,\"Rows Removed by Filter\":500000}}",
            "\"plan\":{\"Plan\":{\"Node Type\":\"Seq Scan\",\"Actual Rows\":50000,\"Actual Loops\":1,\"Rows Removed by Filter\":500000}}",
            "\"plan\":{\"Plan\":{\"Node Type\":\"Sort\",\"Actual Rows\":10,\"Actual Loops\":1,\"Sort Space Type\":\"Memory\",\"Sort Space Used\":90000}}"
    })
    public void ignoresEstimatesAloneAndLowImpactOperators(String data) throws IOException {
        assertThat(scan(sample("Query.java", SQL, data))).isEmpty();
    }

    @Test
    public void tableStatisticsAreSpecificToTheMeasuredRelationAndSchema() throws IOException {
        String tables = """
                "tables":[
                {"relname":"customer","schemaname":"tenant","n_live_tup":420000,"n_dead_tup":250001,"n_mod_since_analyze":395001},
                {"relname":"customer","schemaname":"shadow","n_live_tup":110000,"n_dead_tup":700000,"n_mod_since_analyze":845001}
                ]
                """;
        String measured = PLAN.replace("\"Filter\"", "\"Relation Name\":\"customer\",\"Schema\":\"tenant\",\"Filter\"");
        String manifest = sample("Query.java", SQL, measured).replace("\"queries\"", tables + ",\"queries\"");
        assertThat(scan(manifest)).singleElement().satisfies(item ->
                assertThat(item.message()).contains("395001", "250001").doesNotContain("845001", "tenant", "customer"));
        assertThat(scan(manifest.replace("\"Schema\":\"tenant\",", ""))).singleElement().satisfies(item ->
                assertThat(item.message()).doesNotContain("395001", "845001", "250001"));
        assertThat(scan(sample("Query.java", SQL, tables))).isEmpty();
        assertThat(scan(sample("Query.java", SQL, measured + "," + tables.replace("395001", "99.5"))))
                .singleElement().satisfies(item -> assertThat(item.message()).contains("250001").doesNotContain("ANALYZE"));
    }

    @Test
    public void doesNotMatchJpqlWithIdenticalText() throws IOException {
        String code = JAVA.replace("JdbcTemplate", "EntityManager").replace("queryForList", "createQuery");
        assertThat(RuleExampleRunner.check(new MeasuredDatabaseCostRule(),
                Map.of("plans.json", sample("Query.java", SQL, PLAN), "Query.java", code), folder)).isEmpty();
    }
}
