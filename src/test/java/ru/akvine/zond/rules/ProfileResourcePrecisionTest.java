package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ComposeUnpinnedImageRule;
import ru.akvine.zond.rules.logical.MessageBundleMismatchRule;
import ru.akvine.zond.rules.logical.ProfilePropertyMissingRule;
import ru.akvine.zond.rules.performance.LogRootLevelDebugRule;
import ru.akvine.zond.rules.security.ComposeDatabasePortExposedRule;
import ru.akvine.zond.rules.security.ComposePrivilegedServiceRule;
import ru.akvine.zond.rules.security.ComposeSecretInEnvironmentRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class ProfileResourcePrecisionTest {
    @TempDir
    public Path folder;

    @Test
    public void testOnlySettingsAreNotRequiredByProductionReaders() {
        ProjectFixture app = new ProjectFixture(folder)
                .source("src/test/java/Fixture.java", """
                        class Fixture { @Value("${parser.package-name}") String path; }
                        """)
                .write("application-prod.properties", "spring.application.name=app\n")
                .write("application-test.properties", "parser.package-name=tests\n");
        assertThat(app.check(new ProfilePropertyMissingRule())).isEmpty();
        app.source("src/main/java/App.java", "class App { @Value(\"${parser.package-name}\") String path; }");
        assertThat(app.check(new ProfilePropertyMissingRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("parser.package-name"));
    }

    @Test
    public void excludesOnlyIndependentResourceFilesWithTracedLoad() {
        ProjectFixture app = new ProjectFixture(folder)
                .source("Readers.java", """
                        class Readers {
                            Environment environment;
                            void read(String tenant) throws Exception {
                                String path = environment.getRequiredProperty("tenants.files." + tenant);
                                Properties properties = new Properties();
                                properties.load(loader.getResource(path).getInputStream());
                                String unrelated = environment.getProperty("other.resource");
                            }
                        }
                        """)
                .write("application-local.properties", """
                        tenants.files.red=classpath:application-red.properties
                        other.resource=classpath:application-blue.properties
                        """)
                .write("application-red.properties", "unique.red=1\n")
                .write("application-blue.properties", "unique.blue=1\n");
        assertThat(app.check(new ProfilePropertyMissingRule())).hasSize(2)
                .allSatisfy(issue -> assertThat(issue.message()).doesNotContain("unique.red"));
        app.source("App.java", "@Profile(\"red\") class App {}");
        assertThat(app.check(new ProfilePropertyMissingRule())).hasSize(3)
                .anySatisfy(issue -> assertThat(issue.message()).contains("unique.red"));
    }

    @Test
    public void recognizesMixedAlphabetsAndDroppedCharacterWithoutInventingFallback() {
        ProjectFixture app = new ProjectFixture(folder)
                .write("messages_en.properties", "menu.CHECK=Check\nom.example.save=Save\n")
                .write("messages_ru.properties", "menu.СHECK=Проверить\ncom.example.save=Сохранить\n");
        assertThat(app.check(new MessageBundleMismatchRule())).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("U+0421", "U+0043", "om.example.save", "U+0063")
                        .doesNotContain("будет показан ключ"));
    }

    @Test
    public void debugLoggingUsesActualSelectionAndProfilePolarity() {
        ProjectFixture app = new ProjectFixture(folder)
                .write("src/main/resources/application-local.properties", "logging.config=classpath:logs/logback-spring-local.xml\n")
                .write("src/main/resources/logs/logback-spring-local.xml", """
                        <configuration><root level="DEBUG"/></configuration>
                        """)
                .write("src/main/resources/logback-spring.xml", """
                        <configuration>
                            <springProfile name="dev"><root level="DEBUG"/></springProfile>
                            <springProfile name="!dev"><root level="TRACE"/></springProfile>
                        </configuration>
                        """);
        assertThat(app.lines(new LogRootLevelDebugRule())).containsExactly("logback-spring.xml:3");
        app.write("src/main/resources/application-prod.properties", "logging.config=classpath:logs/logback-spring-local.xml\n");
        assertThat(app.check(new LogRootLevelDebugRule())).hasSize(2);
    }

    @Test
    public void distinguishesLocalImageNamesAndDescribesOnlyWhatComposeEstablishes() {
        ProjectFixture app = new ProjectFixture(folder).write("docker-compose.yml", """
                services:
                  built:
                    image: local-app
                    build: .
                  only:
                    image: local-app
                    build: .
                    pull_policy: build
                  remote:
                    image: postgres:latest
                    environment:
                      DB_PASSWORD: literal-42-Pa55
                      API_TOKEN: dummy-value-for-tests
                    ports:
                      - "5433:5432"
                    volumes:
                      - /var/run/docker.sock:/var/run/docker.sock
                """);
        assertThat(app.check(new ComposeUnpinnedImageRule())).extracting(Violation::errorLevel)
                .containsExactly(ErrorLevel.INFO, ErrorLevel.MAJOR);
        assertThat(app.check(new ComposeUnpinnedImageRule()).getFirst().confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(app.check(new ComposeDatabasePortExposedRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("Compose").doesNotContain("файрвола"));
        assertThat(app.check(new ComposeSecretInEnvironmentRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("DB_PASSWORD").doesNotContain("literal-42-Pa55", "dummy-value"));
        assertThat(app.check(new ComposePrivilegedServiceRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("монтирует").doesNotContain("взлом"));
    }
}
