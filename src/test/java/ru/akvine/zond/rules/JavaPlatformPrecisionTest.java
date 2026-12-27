package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.ConflictingGarbageCollectorsRule;
import ru.akvine.zond.rules.logical.GradleSourceTargetRule;
import ru.akvine.zond.rules.logical.GradleToolchainReleaseRule;
import ru.akvine.zond.rules.logical.LockedAotOptionRule;
import ru.akvine.zond.rules.logical.RemovedAotCompilerRule;
import ru.akvine.zond.rules.logical.RemovedHotSpotOptionRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class JavaPlatformPrecisionTest {
    @TempDir
    private Path dir;

    @Test
    public void releaseOverridesSourceTargetButNotCompilerCapability() {
        String build = """
                java {
                    toolchain { languageVersion = JavaLanguageVersion.of(11) }
                    sourceCompatibility = '17'
                    targetCompatibility = '8'
                }
                """;
        ProjectFixture app = new ProjectFixture(dir).write("build.gradle", build);
        assertThat(app.lines(new GradleToolchainReleaseRule())).containsExactly("build.gradle:3");
        assertThat(app.check(new GradleSourceTargetRule())).isEmpty();
        app.write("build.gradle", build.replace("of(11)", "of(21)"));
        assertThat(app.lines(new GradleSourceTargetRule())).containsExactly("build.gradle:4");
        app.write("build.gradle", build + "compileJava { options.release.set(8) }");
        assertThat(app.check(new GradleToolchainReleaseRule())).isEmpty();
        assertThat(app.check(new GradleSourceTargetRule())).isEmpty();
        app.write("build.gradle", build + "tasks.compileJava.options.release.set(17)");
        assertThat(app.lines(new GradleToolchainReleaseRule())).containsExactly("build.gradle:6");
        assertThat(app.check(new GradleSourceTargetRule())).isEmpty();
    }

    @Test
    public void taskCompilerAndTestTasksPreventUnwarrantedInference() {
        ProjectFixture app = new ProjectFixture(dir).write("build.gradle.kts", """
                java { toolchain.languageVersion.set(JavaLanguageVersion.of(11)) }
                tasks.compileJava {
                    javaCompiler.set(customCompiler)
                    options.release.set(17)
                }
                tasks.named<JavaCompile>("compileTestJava") {
                    sourceCompatibility = "21"
                    targetCompatibility = "11"
                }
                """);
        assertThat(app.check(new GradleToolchainReleaseRule())).isEmpty();
        assertThat(app.check(new GradleSourceTargetRule())).isEmpty();
    }

    @Test
    public void compilerBelongsToRunStageAndDoesNotTriggerOnText() {
        ProjectFixture app = docker("""
                FROM eclipse-temurin:11 AS legacy
                RUN jaotc --module java.base
                FROM eclipse-temurin:21 AS current
                RUN echo 'jaotc --module java.base'
                RUN ["jaotc","--module","java.base"]
                FROM current
                RUN $JAVA_HOME/bin/jaotc --module java.base
                FROM legacy
                RUN jaotc --module java.base
                """);
        assertThat(app.lines(new RemovedAotCompilerRule())).containsExactly("Dockerfile:5", "Dockerfile:7");
    }

    @Test
    public void respectsReplacedCommandsAndReportsTheFileOfTheOption() {
        ProjectFixture app = docker("""
                FROM eclipse-temurin:21
                ENTRYPOINT ["java"]
                CMD ["-XX:+PrintAOT", "-jar", "app.jar"]
                """).write("compose.yaml", """
                services:
                  orders:
                    build: .
                    command: ["-jar", "app.jar", "-XX:+PrintAOT"]
                """);
        assertThat(app.check(new RemovedHotSpotOptionRule())).isEmpty();
        app.write("compose.yaml", """
                services:
                  orders:
                    build: .
                    command: ["-XX:+PrintAOT", "-jar", "app.jar"]
                """);
        assertThat(app.lines(new RemovedHotSpotOptionRule())).containsExactly("compose.yaml:4");
    }

    @ParameterizedTest
    @ValueSource(strings = {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"})
    public void readsJvmEnvironmentButNeverCopiesItsValues(String name) {
        ProjectFixture app = docker("""
                FROM eclipse-temurin:21
                ENV %s="-XX:AOTLibrary=private-path"
                ENTRYPOINT ["java","Main"]
                """.formatted(name));
        assertThat(app.lines(new RemovedHotSpotOptionRule())).containsExactly("Dockerfile:2");
        assertThat(app.check(new RemovedHotSpotOptionRule()).getFirst().message()).doesNotContain("private-path");
    }

    @Test
    public void doesNotMixUpExperimentalAndRemovedOptions() {
        String docker = """
                FROM eclipse-temurin:%d
                ENTRYPOINT ["java", "-XX:+UseAOT", "-XX:+UnlockExperimentalVMOptions", "Main"]
                """;
        ProjectFixture app = docker(docker.formatted(11));
        assertThat(app.lines(new LockedAotOptionRule())).containsExactly("Dockerfile:2");
        assertThat(app.check(new RemovedHotSpotOptionRule())).isEmpty();
        app.write("Dockerfile", docker.formatted(21));
        assertThat(app.check(new LockedAotOptionRule())).isEmpty();
        assertThat(app.lines(new RemovedHotSpotOptionRule())).containsExactly("Dockerfile:2");
        app.write("Dockerfile", docker.formatted(21).replace("UnlockExperimentalVMOptions", "IgnoreUnrecognizedVMOptions"));
        assertThat(app.check(new RemovedHotSpotOptionRule())).isEmpty();
    }

    @Test
    public void resolvesCollectorsAcrossPodEnvironmentAndCommand() {
        String spec = """
                apiVersion: v1
                kind: Pod
                metadata: {name: orders}
                spec:
                  containers:
                    - name: orders
                      image: eclipse-temurin:21
                      env:
                        - name: JAVA_TOOL_OPTIONS
                          value: -XX:+UseG1GC
                      command: ["java","-XX:+UseSerialGC","Main"]
                """;
        ProjectFixture app = new ProjectFixture(dir).write("pod.yaml", spec);
        assertThat(app.lines(new ConflictingGarbageCollectorsRule())).containsExactly("pod.yaml:11");
        app.write("pod.yaml", spec.replace("\"-XX:+UseSerialGC\"", "\"-XX:-UseG1GC\",\"-XX:+UseSerialGC\""));
        assertThat(app.check(new ConflictingGarbageCollectorsRule())).isEmpty();
    }

    private ProjectFixture docker(String source) {
        return new ProjectFixture(dir).write("Dockerfile", source);
    }
}
