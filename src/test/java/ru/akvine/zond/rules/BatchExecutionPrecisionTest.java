package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.logical.EmptyJdbcBatchRule;
import ru.akvine.zond.rules.performance.BatchOutsideTransactionRule;
import ru.akvine.zond.rules.performance.JdbcUrlWithoutBatchRewriteRule;
import ru.akvine.zond.rules.performance.UntypedBatchParametersRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class BatchExecutionPrecisionTest {
    private static final String BATCH = """
            import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
            class Store {
                NamedParameterJdbcTemplate template;
                public void insert(String sql) {
                    template.batchUpdate(sql, new Map[] {});
                    template.batchUpdate(sql, new SqlParameterSource[0]);
                    Map[] rows = {};
                    template.batchUpdate(sql, rows);
                }
            }
            """;

    @Test
    public void emptyNamedBatchNeverReachesTheDriver(@TempDir Path root) {
        assertThat(RuleTests.lines(new EmptyJdbcBatchRule(), BATCH)).containsExactly(5, 6, 8);
        ProjectFixture app = new ProjectFixture(root)
                .write("src/main/resources/application.properties", "spring.datasource.url=jdbc:mysql://db/app\n")
                .source("Store.java", BATCH);
        assertThat(app.check(new BatchOutsideTransactionRule())).isEmpty();
        assertThat(app.check(new UntypedBatchParametersRule())).isEmpty();
        assertThat(app.check(new JdbcUrlWithoutBatchRewriteRule())).isEmpty();
    }

    @Test
    public void anEmptyParameterMapIsOneRowAndAnEmptyArrayIsNone() {
        String code = """
                class Store {
                    public void insert(NamedParameterJdbcOperations template, String sql, Map[] incoming) {
                        template.batchUpdate(sql, new Map[] {Map.of()});
                        template.batchUpdate(sql, new Map[1]);
                        template.batchUpdate(sql, incoming);
                        Map[] rows = new Map[0];
                        rows = incoming;
                        template.batchUpdate(sql, rows);
                        template.batchUpdate(sql, new Map[1 - 1]);
                    }
                }
                """;
        assertThat(RuleTests.lines(new EmptyJdbcBatchRule(), code)).containsExactly(9);
        assertThat(RuleTests.check(new EmptyJdbcBatchRule(), BATCH.replace("org.springframework.jdbc", "vendor.jdbc"))).isEmpty();
        assertThat(RuleTests.check(new EmptyJdbcBatchRule(), code.replace("NamedParameterJdbcOperations", "Registry"))).isEmpty();
    }

    @Test
    public void batchWritersFromSiblingApplicationsDoNotAffectReadOnlyService(@TempDir Path root) {
        ProjectFixture app = new ProjectFixture(root);
        for (String module : List.of("reader", "writer", "configured")) {
            String execute = module.equals("reader") ? "jdbc.queryForList(sql);" : "jdbc.batchUpdate(sql, rows);";
            String configuration = module.equals("configured") ? "?reWriteBatchedInserts=true" : "";
            app.write(module + "/pom.xml", "<project/>")
                    .source(root.resolve(module + "/src/main/java/Application.java").toString(), """
                            @SpringBootApplication class Application {
                                public void save(JdbcTemplate jdbc, String sql, List<Object[]> rows) {
                                    %s
                                }
                            }
                            """.formatted(execute))
                    .write(module + "/src/main/resources/application.properties",
                            "spring.datasource.url=jdbc:postgresql://db/app" + configuration);
        }
        assertThat(app.check(new JdbcUrlWithoutBatchRewriteRule())).singleElement()
                .satisfies(finding -> assertThat(finding.file().startsWith(root.resolve("writer"))).isTrue());
    }

    @Test
    public void rewriteOptionMustBeEnabledForTheCorrespondingSource(@TempDir Path root) {
        ProjectFixture app = new ProjectFixture(root)
                .write("src/main/resources/application.properties", """
                        first.datasource.url=jdbc:postgresql://db/app?reWriteBatchedInserts=true
                        second.datasource.url=jdbc:postgresql://db/app
                        third.datasource.url=jdbc:postgresql://db/app?reWriteBatchedInserts=false
                        fourth.datasource.url=jdbc:postgresql://db/app
                        fourth.datasource.hikari.data-source-properties.reWriteBatchedInserts=true
                        fifth.datasource.url=${DB_URL:jdbc:postgresql://db/app?reWriteBatchedInserts=true}
                        sixth.datasource.url=jdbc:postgresql://db/app?reWriteBatchedInserts=${REWRITE:true}
                        """)
                .source("Store.java", "class Store { public void save(JdbcTemplate jdbc) { jdbc.batchUpdate(sql, rows); } }");
        assertThat(app.lines(new JdbcUrlWithoutBatchRewriteRule()))
                .containsExactly("application.properties:2", "application.properties:3");
    }
}
