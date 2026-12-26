package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.performance.BatchOutsideTransactionRule;
import ru.akvine.zond.rules.performance.UntypedBatchParametersRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class BatchConfigurationPrecisionTest {
    private static final String PROPERTY = "spring.jdbc.getParameterType.ignore";
    private static final String OLD = "plugins { id 'org.springframework.boot' version '2.7.0' }\n";
    private static final String MODERN = "plugins { id 'org.springframework.boot' version '3.2.1' }\n";
    private static final String STORE = """
            @SpringBootApplication class Store {
                public void write(NamedParameterJdbcTemplate jdbc, String query, Map[] rows) {
                    jdbc.batchUpdate(query, rows);
                }
            }
            """;

    @TempDir
    private Path root;

    @Test
    public void onlyAnEffectiveSettingCanDisableTheCheck() {
        for (String code : List.of(
                "System.getProperty(\"" + PROPERTY + "\");",
                "System.setProperty(\"" + PROPERTY + "\", \"false\");",
                "SpringProperties.setProperty(\"" + PROPERTY + "\", \"false\");",
                "SpringProperties.setFlag(\"custom." + PROPERTY + "\");",
                "Settings.setFlag(\"" + PROPERTY + "\");",
                "String example = \"" + PROPERTY + "\";")) {
            ProjectFixture project = project("ineffective", OLD, "postgresql")
                    .source("Config.java", "class Config { public void settings() { " + code + " } }");
            assertThat(project.lines(new UntypedBatchParametersRule())).as(code).containsExactly("Store.java:3");
        }
        for (String code : List.of(
                "System.setProperty(\"" + PROPERTY + "\", \"true\");",
                "SpringProperties.setProperty(\"" + PROPERTY + "\", \"true\");",
                "SpringProperties.setFlag(\"" + PROPERTY + "\");")) {
            ProjectFixture project = project("configured", OLD, "postgresql")
                    .source("Config.java", "class Config { public void settings() { " + code + " } }");
            assertThat(project.check(new UntypedBatchParametersRule())).as(code).isEmpty();
        }
    }

    @Test
    public void springPropertiesIsAClasspathFileSeparateFromBootEnvironment() {
        ProjectFixture app = project("config", OLD, "postgresql")
                .write("src/main/resources/application.properties", PROPERTY + "=true\n")
                .write("src/test/resources/spring.properties", PROPERTY + "=true\n")
                .write("Dockerfile", "# java -D" + PROPERTY + "=true -jar app.jar\n")
                .write("src/main/resources/spring.properties", PROPERTY + "=false\n");
        assertThat(app.lines(new UntypedBatchParametersRule())).containsExactly("Store.java:3");
        app.write("src/main/resources/spring.properties", PROPERTY + "=true\n");
        assertThat(app.check(new UntypedBatchParametersRule())).isEmpty();

        assertThat(project("docker", OLD, "mysql")
                .write("Dockerfile", "ENTRYPOINT [\"java\",\"-D" + PROPERTY + "=true\",\"-jar\",\"app.jar\"]\n")
                .check(new UntypedBatchParametersRule())).isEmpty();
        assertThat(project("comment", OLD, "mysql")
                .write("Dockerfile", "# -D" + PROPERTY + "=true\n")
                .lines(new UntypedBatchParametersRule())).containsExactly("Store.java:3");
    }

    @Test
    public void driverAndExplicitPropertyOverrideTheSpringBootDefault() {
        for (String driver : List.of("postgresql", "sqlserver")) {
            ProjectFixture app = project(driver, MODERN, driver);
            assertThat(app.check(new UntypedBatchParametersRule())).as(driver).isEmpty();
            app.write("src/main/resources/spring.properties", PROPERTY + "=false\n");
            assertThat(app.lines(new UntypedBatchParametersRule())).as(driver).containsExactly("Store.java:3");
        }
        for (String driver : List.of("mysql", "oracle", "h2")) {
            assertThat(project(driver, MODERN, driver).lines(new UntypedBatchParametersRule()))
                    .as(driver).containsExactly("Store.java:3");
        }
    }

    @Test
    public void explicitJdbcVersionOverridesTheBootVersion() {
        assertThat(project("override", MODERN + "dependencies {\n"
                + "    implementation 'org.springframework:spring-jdbc:6.0.13'\n}\n", "postgresql")
                .lines(new UntypedBatchParametersRule())).containsExactly("Store.java:3");
        assertThat(project("jdbc", "dependencies {\n"
                + "    implementation 'org.springframework:spring-jdbc:6.1.2'\n}\n", "postgresql")
                .check(new UntypedBatchParametersRule())).isEmpty();
    }

    @Test
    public void siblingsHaveIndependentDriversVersionsAndSettings() {
        ProjectFixture app = new ProjectFixture(root);
        for (String name : List.of("Modern", "Legacy", "Configured", "Mysql")) {
            String driver = name.equals("Mysql") ? "mysql" : "postgresql";
            app.write(name + "/build.gradle", name.equals("Modern") ? MODERN : OLD)
                    .write(name + "/src/main/resources/application.properties", "spring.datasource.url=jdbc:" + driver + "://db/app\n")
                    .source(root.resolve(name + "/src/main/java/" + name + ".java").toString(), STORE.replace("Store", name));
        }
        app.write("Configured/src/main/resources/spring.properties", PROPERTY + "=true\n");
        assertThat(app.lines(new UntypedBatchParametersRule())).containsExactly("Legacy.java:3", "Mysql.java:3");
        assertThat(app.lines(new BatchOutsideTransactionRule())).containsExactly("Mysql.java:3");
    }

    @Test
    public void testProfilesAndTestDriversDoNotOverrideProduction() {
        ProjectFixture app = project("profiles", MODERN
                + "dependencies {\n    testImplementation 'com.mysql:mysql-connector-j:8.2.0'\n}\n", "postgresql")
                .write("src/main/resources/application.yml", """
                        ---
                        spring:
                          config.activate.on-profile: test
                          datasource.url: jdbc:mysql://test/app
                        """);
        assertThat(app.check(new BatchOutsideTransactionRule())).isEmpty();
        assertThat(app.check(new UntypedBatchParametersRule())).isEmpty();
    }

    private ProjectFixture project(String name, String build, String database) {
        return new ProjectFixture(root.resolve(name)).write("build.gradle", build)
                .write("src/main/resources/application.properties", "spring.datasource.url=jdbc:" + database + "://db/app\n")
                .source("Store.java", STORE);
    }
}
