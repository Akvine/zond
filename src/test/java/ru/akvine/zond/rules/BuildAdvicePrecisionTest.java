package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.DuplicateDependencyRule;
import ru.akvine.zond.rules.codesmell.TestDependencyInMainScopeRule;
import ru.akvine.zond.rules.logical.DockerUnpinnedImageRule;
import ru.akvine.zond.rules.security.DockerRootUserRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class BuildAdvicePrecisionTest {
    @TempDir
    public Path folder;

    @Test
    public void missingVersionDoesNotProveAConflict() {
        ProjectFixture app = new ProjectFixture(folder).write("pom.xml", """
                <project>
                    <properties><lib.version>1.3</lib.version></properties>
                    <dependencies>
                        <dependency><groupId>app</groupId><artifactId>lib</artifactId></dependency>
                        <dependency><groupId>app</groupId><artifactId>lib</artifactId><version>${lib.version}</version></dependency>
                        <dependency><groupId>app</groupId><artifactId>lib</artifactId><classifier>tests</classifier></dependency>
                        <dependency><groupId>app</groupId><artifactId>lib</artifactId><type>test-jar</type></dependency>
                    </dependencies>
                    <profiles>
                        <profile><id>debug</id><dependencies>
                            <dependency><groupId>app</groupId><artifactId>lib</artifactId></dependency>
                        </dependencies></profile>
                    </profiles>
                </project>
                """);
        assertThat(app.check(new DuplicateDependencyRule())).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(5);
            assertThat(issue.message()).contains("строке 4", "итоговую версию").doesNotContain("''", "с другой версией");
        });
    }

    @Test
    public void distinguishesClassifiersAndConfigurationsFromDuplicateVersions() {
        ProjectFixture app = new ProjectFixture(folder).write("build.gradle", """
                dependencies {
                    implementation 'com.example:api:1.0'
                    implementation 'com.example:api:1.0:sources'
                    implementation 'com.example:api:1.0@zip'
                    annotationProcessor 'com.example:api:1.0'
                    implementation 'com.example:api:2.0'
                }
                """);
        assertThat(app.check(new DuplicateDependencyRule())).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(6);
            assertThat(issue.message()).contains("1.0", "2.0");
        });
    }

    @Test
    public void artifactNameAloneRemainsAHint() {
        ProjectFixture app = new ProjectFixture(folder).write("build.gradle", """
                implementation 'com.example:internal-test:1.0'
                testImplementation 'com.example:helper-test:1.0'
                implementation 'org.mockito:mockito-core:5.0'
                """);
        assertThat(app.check(new TestDependencyInMainScopeRule())).extracting(Violation::confidence)
                .containsExactly(Confidence.SUSPICION, Confidence.PROBABLE);
    }

    @Test
    public void tracksStageInheritanceAndOverridesIndependentlyOfCopy() {
        ProjectFixture app = new ProjectFixture(folder)
                .write("first/Dockerfile", """
                        FROM --platform=linux/amd64 java:21 AS base
                        USER app
                        FROM BASE AS middle
                        FROM middle
                        """)
                .write("second/Dockerfile", """
                        FROM java:21 AS build
                        USER 1001
                        FROM java:21
                        COPY --from=build /app.jar /app.jar
                        """);
        assertThat(app.check(new DockerUnpinnedImageRule())).isEmpty();
        assertThat(app.check(new DockerRootUserRule())).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(3);
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(issue.message()).contains("зависит от базового образа");
        });
    }

    @Test
    public void onlyExplicitFinalUidIsCertain() {
        ProjectFixture app = new ProjectFixture(folder)
                .write("first/Dockerfile", "FROM base AS runtime\nUSER 0:app\nFROM runtime\n")
                .write("second/Dockerfile", "FROM app:2\nUSER root\nUSER app:0\n")
                .write("third/Dockerfile", "FROM app:2\nUSER ${RUN_AS}\n");
        assertThat(app.check(new DockerRootUserRule())).extracting(Violation::confidence)
                .containsExactlyInAnyOrder(Confidence.CONFIRMED, Confidence.SUSPICION);
        assertThat(app.lines(new DockerUnpinnedImageRule())).containsExactly("Dockerfile:1");
    }
}
