package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.BatchOutsideTransactionRule;

public class LiquibaseBatchPrecisionTest {
    private static final String MIGRATION = """
            package sample;
            import liquibase.change.custom.CustomTaskChange;
            import liquibase.database.Database;
            import java.sql.Connection;
            import java.util.List;
            import javax.sql.DataSource;
            import org.springframework.jdbc.core.JdbcTemplate;
            import org.springframework.jdbc.datasource.SingleConnectionDataSource;
            public class ImportTask implements CustomTaskChange {
                public void execute(Database db) throws Exception {
                    persist(template(db), input());
                }
                private JdbcTemplate template(Database source) throws Exception {
                    Connection connection = source.getConnection().getUnderlyingConnection();
                    DataSource local = new SingleConnectionDataSource(connection, true);
                    return new JdbcTemplate(local);
                }
                private void persist(JdbcTemplate jdbc, List<Object[]> rows) {
                    jdbc.batchUpdate("insert into t values (?)", rows);
                    flush(jdbc, rows);
                }
                private static void flush(JdbcTemplate template, List<Object[]> rows) {
                    template.batchUpdate("insert into log values (?)", rows);
                }
            }
            """;

    @TempDir
    public Path root;

    @Test
    public void tracesAnExternalConnectionThroughFactoryAliasesAndPrivateDelegates() {
        assertThat(scan(app(MIGRATION))).hasSize(2).allSatisfy(issue -> {
            assertThat(issue.message()).contains("Liquibase", "runInTransaction").doesNotContain("@Transactional");
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
        });
    }

    @Test
    public void readsTheModeOnlyForTheRightCustomChange() {
        ProjectFixture app = app(MIGRATION).write("src/main/resources/db/changelog.xml", """
                <databaseChangeLog>
                    <changeSet id="one" author="qa" runInTransaction="false">
                        <customChange class="sample.ImportTask"/>
                    </changeSet>
                    <changeSet id="two" author="qa">
                        <customChange class="another.ImportTask"/>
                    </changeSet>
                </databaseChangeLog>
                """);
        assertThat(scan(app)).hasSize(2).allSatisfy(issue ->
                assertThat(issue.message()).contains("Liquibase", "runInTransaction=false").doesNotContain("@Transactional"));
    }

    @Test
    public void doesNotInferAnActiveTransactionFromTheDefaultModeInYaml() {
        ProjectFixture app = app(MIGRATION).write("src/main/resources/db/changelog.yml", """
                databaseChangeLog:
                  - changeSet:
                      id: two
                      author: qa
                      changes:
                        - customChange:
                            class: sample.ImportTask
                """);
        assertThat(scan(app)).hasSize(2).allSatisfy(issue -> {
            assertThat(issue.message()).contains("runInTransaction=true").doesNotContain("@Transactional");
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
        });
    }

    @Test
    public void preservesOrdinaryAdviceForMixedOriginsAndIndependentDataSources() {
        for (String code : List.of(
                MIGRATION.replace("persist(template(db), input());",
                        "persist(template(db), input()); persist(other(), input());"),
                MIGRATION.replace("new JdbcTemplate(local)", "new JdbcTemplate(independentPool())"),
                MIGRATION.replace("import liquibase.change.custom.CustomTaskChange;",
                        "import test.CustomTaskChange;"),
                MIGRATION.replace("getUnderlyingConnection()", "getUnrelatedConnection()"),
                MIGRATION.replace("new SingleConnectionDataSource(connection, true)",
                        "new SingleConnectionDataSource(other(), true)"))) {
            assertThat(scan(app(code))).hasSize(2).allSatisfy(issue ->
                    assertThat(issue.message()).doesNotContain("Liquibase").contains("@Transactional"));
        }
    }

    private ProjectFixture app(String code) {
        return new ProjectFixture(root)
                .write("src/main/resources/application.properties", "spring.datasource.url=jdbc:mysql://db/app\n")
                .source("sample/ImportTask.java", code);
    }

    private List<Violation> scan(ProjectFixture fixture) {
        return fixture.check(new BatchOutsideTransactionRule());
    }
}
