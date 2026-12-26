package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.performance.JdbcUrlWithoutBatchRewriteRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class BatchRewriteScopePrecisionTest {
    @TempDir
    private Path root;
    private final JdbcUrlWithoutBatchRewriteRule rule = new JdbcUrlWithoutBatchRewriteRule();

    @Test
    public void aSetterAffectsOnlyTheSameDataSourceAndUsesTheLastValue() {
        ProjectFixture app = new ProjectFixture(root).source("Writer.java", """
                class Writer {
                    public void save(JdbcTemplate jdbc, List<Object[]> rows) {
                        jdbc.batchUpdate("insert into t values (?)", rows);
                        HikariConfig first = new HikariConfig();
                        HikariConfig alias = first;
                        HikariConfig second = new HikariConfig();
                        first.setJdbcUrl("jdbc:postgresql://db/first");
                        second.setJdbcUrl("jdbc:postgresql://db/second");
                        alias.addDataSourceProperty("reWriteBatchedInserts", true);
                        HikariConfig third = new HikariConfig();
                        third.setJdbcUrl("jdbc:postgresql://db/third");
                        third.addDataSourceProperty("reWriteBatchedInserts", true);
                        third.addDataSourceProperty("reWriteBatchedInserts", false);
                    }
                }
                """);
        assertThat(app.lines(rule)).containsExactly("Writer.java:11", "Writer.java:8");
    }

    @Test
    public void propertiesAreReadAtConnectionCreationAndUnrelatedMapsAreIgnored() {
        ProjectFixture app = new ProjectFixture(root).source("Writer.java", """
                class Writer {
                    public void save(JdbcTemplate jdbc, List<Object[]> rows) throws Exception {
                        jdbc.batchUpdate("insert into t values (?)", rows);
                        Properties first = new Properties();
                        Properties second = new Properties();
                        first.setProperty("rewriteBatchedStatements","true");
                        DriverManager.getConnection("jdbc:mysql://db/first", first);
                        DriverManager.getConnection("jdbc:mysql://db/second", second);
                        second.setProperty("rewriteBatchedStatements","true");
                        DriverManager.getConnection("jdbc:mysql://db/third", second);
                        DriverManager.getConnection("jdbc:mysql://db/last");
                    }
                }
                """);
        assertThat(app.lines(rule)).containsExactly("Writer.java:11", "Writer.java:8");
    }

    @Test
    public void springPropertiesAreScopedToThePoolDocumentAndEffectiveValue() {
        ProjectFixture app = new ProjectFixture(root)
                .source("Writer.java", "class Writer { public void run(JdbcTemplate jdbc) { jdbc.batchUpdate(sql, args); } }")
                .write("application.properties", """
                        first.datasource.url=jdbc:postgresql://db/one
                        first.datasource.hikari.data-source-properties.reWriteBatchedInserts=true
                        first.datasource.hikari.data-source-properties.reWriteBatchedInserts=false
                        second.datasource.url=jdbc:postgresql://db/two
                        second.datasource.hikari.dataSourceProperties[reWriteBatchedInserts]=true
                        third.datasource.url=jdbc:postgresql://db/three
                        third.datasource.backup.hikari.data-source-properties.reWriteBatchedInserts=true
                        fourth.datasource.url=jdbc:postgresql://db/four
                        fourth.datasource.hikari.data-source-properties.reWriteBatchedInserts=${REWRITE:true}
                        """);
        assertThat(app.lines(rule)).containsExactly("application.properties:1", "application.properties:6");
    }

    @Test
    public void driverOptionsForInsertAreIrrelevantForKnownUpdateOnlyBatches() {
        ProjectFixture app = new ProjectFixture(root)
                .source("Writer.java", """
                        class Writer {
                            public void save(JdbcTemplate jdbc, List<Object[]> rows) {
                                final String sql = "update t set state=? where id=?";
                                jdbc.batchUpdate(sql, rows);
                                jdbc.batchUpdate("delete from t where id=?", rows);
                            }
                        }
                        """)
                .write("application.properties", """
                        first.datasource.url=jdbc:postgresql://db/one
                        second.datasource.url=jdbc:sqlserver://db/two
                        """);
        assertThat(app.check(rule)).isEmpty();
        app.source("More.java", """
                class More {
                    public void add(JdbcTemplate jdbc, List<Object[]> rows) {
                        jdbc.batchUpdate("insert into t values (?,?)", rows);
                    }
                }
                """);
        assertThat(app.check(rule)).hasSize(2);
    }

    @Test
    public void disabledHibernateBatchingAndOnePreparedStatementAreNotBulkWrites() {
        ProjectFixture app = new ProjectFixture(root)
                .source("Writer.java", """
                        class Writer {
                            public void add(Connection connection) throws SQLException {
                                PreparedStatement ps = connection.prepareStatement("insert into t values (?)");
                                ps.setInt(1, 42);
                                ps.addBatch();
                                ps.executeBatch();
                            }
                        }
                        """)
                .write("application.properties", """
                        spring.datasource.url=jdbc:postgresql://db/app
                        spring.jpa.properties.hibernate.jdbc.batch_size=01
                        """);
        assertThat(app.check(rule)).isEmpty();
    }
}
