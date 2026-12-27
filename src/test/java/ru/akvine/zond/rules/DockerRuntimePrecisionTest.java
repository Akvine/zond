package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.parsers.JsonDocument;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;
import ru.akvine.zond.rules.files.ComposeFiles;
import ru.akvine.zond.rules.files.Dockerfiles;
import ru.akvine.zond.rules.logical.DockerAmbiguousStageRule;
import ru.akvine.zond.rules.logical.DockerIgnoredCommandRule;
import ru.akvine.zond.rules.logical.DockerJavaOlderThanBuildRule;
import ru.akvine.zond.rules.logical.DockerLiteralJavaOptionRule;
import ru.akvine.zond.rules.logical.DockerMissingBuildArgumentRule;
import ru.akvine.zond.rules.logical.DockerShadowedInstructionRule;
import ru.akvine.zond.rules.logical.DockerStageCycleRule;
import ru.akvine.zond.rules.logical.JavaOptsNotAppliedRule;
import ru.akvine.zond.rules.performance.DockerDependencyCacheRule;
import ru.akvine.zond.rules.resources.DockerShellFormEntrypointRule;
import ru.akvine.zond.rules.resources.DockerStalePackageIndexRule;
import ru.akvine.zond.rules.resources.DockerUselessDeleteRule;
import ru.akvine.zond.rules.resources.JvmWithoutExitOnOutOfMemoryRule;
import ru.akvine.zond.rules.support.deployment.ComposeBuild;
import ru.akvine.zond.rules.support.deployment.ContainerCommand;
import ru.akvine.zond.rules.support.deployment.DockerBuild;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class DockerRuntimePrecisionTest {
    private static final String BASE = "FROM eclipse-temurin:21\n";
    private static final String START = "ENTRYPOINT [\"java\",\"-jar\",\"app.jar\"]\n";
    private static final String EXIT = "-XX:+ExitOnOutOfMemoryError";
    private static final String STAGE = """
            FROM eclipse-temurin:17 AS build
            ENV JAVA_TOOL_OPTIONS="-XX:+ExitOnOutOfMemoryError"
            ENTRYPOINT ["java"]
            CMD ["-jar", "app.jar"]
            """;

    @TempDir
    private Path dir;

    @Test
    public void emptyMapsAndListsRetainTheirTypes() {
        List<String> document = List.of("{\"array\":[],\"object\":{},\"off\":null}");
        YamlNode json = JsonDocument.parse(document, new ArrayList<>()).orElseThrow();
        YamlNode yaml = YamlParser.parse(document).orElseThrow().getFirst();
        for (YamlNode node : List.of(json, yaml)) {
            assertThat(node.get("array").isList()).isTrue();
            assertThat(node.get("array").isMap()).isFalse();
            assertThat(node.get("object").isMap()).isTrue();
            assertThat(node.get("object").isList()).isFalse();
            assertThat(node.get("off").isScalar()).isTrue();
            assertThat(node.get("absent").isList()).isFalse();
            assertThat(node.get("absent").isMap()).isFalse();
        }
        assertThat(ContainerCommand.jsonArray("[]")).contains(List.of());
        assertThat(ContainerCommand.jsonArray("[1]")).isEmpty();
    }

    @Test
    public void emptyEntrypointClearsInheritedCommandAndUsesLocalCmd() {
        ProjectFixture app = docker(STAGE + """
                FROM build
                ENV JAVA_TOOL_OPTIONS=
                ENTRYPOINT []
                CMD ["java","-jar","orders.jar"]
                """);
        assertThat(app.lines(new JvmWithoutExitOnOutOfMemoryRule())).containsExactly("Dockerfile:8");
        assertThat(app.check(new DockerShadowedInstructionRule())).isEmpty();
        assertThat(app.check(new DockerIgnoredCommandRule())).isEmpty();
    }

    @Test
    public void environmentOrderAndProgramArgumentsAreSignificant() {
        String arguments = "CMD [\"-XX:-ExitOnOutOfMemoryError\", \"-jar\", \"app.jar\", \"" + EXIT + "\"]\n";
        ProjectFixture app = docker(BASE + "ENV A=x JAVA_TOOL_OPTIONS=" + EXIT + "\nENTRYPOINT [\"java\"]\n" + arguments);
        assertThat(app.lines(new JvmWithoutExitOnOutOfMemoryRule())).containsExactly("Dockerfile:3");
        app.write("Dockerfile", BASE + "ENV _JAVA_OPTIONS=" + EXIT + "\nENTRYPOINT [\"java\"]\n" + arguments);
        assertThat(app.check(new JvmWithoutExitOnOutOfMemoryRule())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ENTRYPOINT [\"java\", \"$JAVA_OPTS\", \"-jar\", \"app.jar\"]",
            "CMD [\"java\", \"-Xmx${HEAP}\", \"-jar\", \"app.jar\"]",
            "ENTRYPOINT [\"java\"]\nCMD [\"-jar\", \"$ARCHIVE\"]"})
    public void literalVariablesInvalidateLaunchWithoutCascadingWarnings(String command) {
        ProjectFixture app = docker(BASE + command);
        assertThat(app.check(new DockerLiteralJavaOptionRule())).hasSize(1);
        assertThat(app.check(new JvmWithoutExitOnOutOfMemoryRule())).isEmpty();
        assertThat(app.check(new JavaOptsNotAppliedRule())).isEmpty();
    }

    @Test
    public void shellExpandsVariablesOnlyBeforeJavaTarget() {
        String env = BASE + "ENV JAVA_OPTS=\"" + EXIT + "\"\n";
        ProjectFixture app = docker(env + "CMD [\"sh\",\"-c\",\"exec java $JAVA_OPTS -jar orders.jar\"]");
        assertThat(app.check(new DockerLiteralJavaOptionRule())).isEmpty();
        assertThat(app.check(new JavaOptsNotAppliedRule())).isEmpty();
        assertThat(app.check(new JvmWithoutExitOnOutOfMemoryRule())).isEmpty();
        assertThat(app.check(new DockerShellFormEntrypointRule())).isEmpty();

        app.write("Dockerfile", env + "CMD [\"sh\",\"-c\",\"java -jar orders.jar $JAVA_OPTS\"]");
        assertThat(app.lines(new JavaOptsNotAppliedRule())).containsExactly("Dockerfile:2");
        assertThat(app.lines(new JvmWithoutExitOnOutOfMemoryRule())).containsExactly("Dockerfile:3");
        assertThat(app.lines(new DockerShellFormEntrypointRule())).containsExactly("Dockerfile:3");
    }

    @Test
    public void heredocsAndEscapeDirectivesDoNotCreateImaginaryCommands() {
        ProjectFixture app = docker("""
                # escape=~
                FROM eclipse-temurin:21
                RUN <<-'END'
                    FROM scratch
                    CMD java -jar build.jar
                END
                COPY <<EOF /sample
                ENV JAVA_TOOL_OPTIONS=-XX:+ExitOnOutOfMemoryError
                EOF
                ENTRYPOINT ["java", ~
                "-jar", "app.jar"]
                """.replace('~', (char) 96));
        assertThat(Dockerfiles.instructions(app.context().textFiles().getFirst())).extracting(Dockerfiles.Instruction::keyword)
                .containsExactly("FROM", "RUN", "COPY", "ENTRYPOINT");
        assertThat(app.lines(new JvmWithoutExitOnOutOfMemoryRule())).containsExactly("Dockerfile:10");
        assertThat(app.check(new DockerShadowedInstructionRule())).isEmpty();
        assertThat(app.check(new DockerShellFormEntrypointRule())).isEmpty();
    }

    @Test
    public void onlyFromInheritsRuntimeAndAnOverridableArgIsConditional() {
        ProjectFixture app = docker(STAGE + "FROM BUILD\n").write("build.gradle",
                "java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }");
        assertThat(app.lines(new DockerJavaOlderThanBuildRule())).containsExactly("Dockerfile:1");
        assertThat(app.check(new JvmWithoutExitOnOutOfMemoryRule())).isEmpty();

        app.write("Dockerfile", STAGE + BASE + "COPY --from=build /app.jar /app.jar\n" + START);
        assertThat(app.check(new DockerJavaOlderThanBuildRule())).isEmpty();
        assertThat(app.lines(new JvmWithoutExitOnOutOfMemoryRule())).containsExactly("Dockerfile:7");

        app.write("Dockerfile", "ARG J=17\nFROM eclipse-temurin:$J\n" + START);
        assertThat(app.check(new DockerJavaOlderThanBuildRule())).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.SUSPICION);
        assertThat(app.check(new DockerMissingBuildArgumentRule())).isEmpty();
    }

    @Test
    public void stageReferencesHandleExternalImagesNumericIndexesAndTransitiveCycles() {
        ProjectFixture app = docker("""
                FROM alpine:3.20 AS sources
                COPY --from=runtime /app.jar /input.jar
                FROM sources AS compile
                FROM compile AS runtime
                """);
        assertThat(app.check(new DockerStageCycleRule())).hasSize(1);
        app.write("Dockerfile", BASE + "COPY --from=0 /app /app");
        assertThat(app.lines(new DockerStageCycleRule())).containsExactly("Dockerfile:2");
        app.write("Dockerfile", BASE + "COPY --from=registry:5000/external:1 /app /app");
        assertThat(app.check(new DockerStageCycleRule())).isEmpty();
        app.write("Dockerfile", "FROM scratch AS Ui\nFROM scratch AS ui\nFROM scratch AS context\n");
        assertThat(app.lines(new DockerAmbiguousStageRule())).containsExactly("Dockerfile:2", "Dockerfile:3");
    }

    @Test
    public void stageScopedArgsAreNotAvailableInFrom() {
        ProjectFixture app = docker("""
                ARG JDK
                FROM --platform=$BUILDPLATFORM eclipse-temurin:$JDK AS builder
                ARG VERSION=21
                FROM eclipse-temurin:$VERSION
                FROM eclipse-temurin:${FALLBACK:-21}
                """);
        assertThat(app.lines(new DockerMissingBuildArgumentRule())).containsExactly("Dockerfile:4");
    }

    @Test
    public void onlyRelatedBuildAndServiceCanSupplyAFlag() {
        ProjectFixture app = docker(BASE + START).write("compose.yaml", """
                services:
                  orders:
                    build: .
                    environment:
                      JAVA_TOOL_OPTIONS: "-XX:+ExitOnOutOfMemoryError"
                  inventory:
                    build: .
                    environment:
                      - JAVA_OPTS=-Xmx128m
                  batch:
                    image: batch:1
                    command: ["/bin/sh", "-c", "echo $$JAVA_OPTS"]
                """);
        assertThat(app.lines(new JvmWithoutExitOnOutOfMemoryRule())).containsExactly("Dockerfile:2");
        assertThat(app.lines(new JavaOptsNotAppliedRule())).containsExactly("compose.yaml:9");
        app.write("compose.yaml", """
                services:
                  external:
                    image: db:1
                    environment:
                      JAVA_TOOL_OPTIONS: "-XX:+ExitOnOutOfMemoryError"
                """);
        assertThat(app.lines(new JvmWithoutExitOnOutOfMemoryRule())).containsExactly("Dockerfile:2");
    }

    @Test
    public void buildTargetUsesItsOwnArgumentsAndOverrides() {
        ProjectFixture app = docker("""
                ARG RUNTIME=17
                FROM eclipse-temurin:$RUNTIME AS app
                ENTRYPOINT ["java"]
                CMD ["-jar", "app.jar"]
                FROM scratch AS export
                """).write("compose.yaml", """
                services:
                  shop:
                    build:
                      context: .
                      target: app
                      args:
                        RUNTIME: 21
                    command: ["-XX:+ExitOnOutOfMemoryError","-jar","orders.jar"]
                """);
        assertThat(app.check(new JvmWithoutExitOnOutOfMemoryRule())).isEmpty();
        ScanContext context = app.context();
        TextFile file = context.textFiles().stream()
                .filter(f -> f.path().endsWith("compose.yaml")).findFirst().orElseThrow();
        ComposeBuild link = ComposeBuild.find(file, ComposeFiles.services(file).get("shop"),
                DockerBuild.of(context));
        assertThat(link).isNotNull();
        assertThat(link.finalStage()).isFalse();
        assertThat(link.image().base()).isEqualTo("eclipse-temurin:21");
        assertThat(link.build().target("app").base()).isEqualTo("eclipse-temurin:17");
    }

    @Test
    public void kubeletSubstitutesParenthesesButNotBashSyntax() {
        String pod = """
                apiVersion: v1
                kind: Pod
                metadata: {name: orders}
                spec:
                  containers:
                    - name: orders
                      image: orders:1
                      command: ["java"]
                      args: ["$(JAVA_OPTS)", "-jar", "app.jar"]
                      env:
                        - {name: JAVA_OPTS, value: "-XX:+ExitOnOutOfMemoryError"}
                """;
        ProjectFixture app = new ProjectFixture(dir).write("pod.yaml", pod);
        assertThat(app.check(new DockerLiteralJavaOptionRule())).isEmpty();
        assertThat(app.check(new JavaOptsNotAppliedRule())).isEmpty();
        assertThat(app.check(new JvmWithoutExitOnOutOfMemoryRule())).isEmpty();
        app.write("pod.yaml", pod.replace("$(JAVA_OPTS)", "$JAVA_OPTS"));
        assertThat(app.lines(new DockerLiteralJavaOptionRule())).containsExactly("pod.yaml:9");
    }

    @Test
    public void cachesAreTiedToToolAndLayerBoundaries() {
        ProjectFixture app = docker(BASE + """
                COPY src ./src
                RUN --mount=type=cache,target=/root/.m2 mvn dependency:go-offline
                RUN --mount=type=cache,target=/home/app/.gradle ./gradlew dependencies
                RUN apt-get update && apt-get install -y unzip
                COPY data.zip /tmp/
                RUN rm -f /tmp/data.zip
                FROM eclipse-temurin:21
                COPY --from=0 /app.jar /app.jar
                """);
        assertThat(app.check(new DockerDependencyCacheRule())).isEmpty();
        assertThat(app.check(new DockerStalePackageIndexRule())).isEmpty();
        assertThat(app.check(new DockerUselessDeleteRule())).isEmpty();

        app.write("Dockerfile", BASE + """
                COPY ["src/main/", "src/main/"]
                RUN --mount=type=cache,target=/root/.npm ./gradlew dependencies
                RUN apt-get update
                RUN apt-get -y install unzip
                COPY data.zip /tmp/
                RUN rm -f /tmp/data.zip
                """);
        assertThat(app.lines(new DockerDependencyCacheRule())).containsExactly("Dockerfile:3");
        assertThat(app.lines(new DockerStalePackageIndexRule())).containsExactly("Dockerfile:5");
        assertThat(app.lines(new DockerUselessDeleteRule())).containsExactly("Dockerfile:7");
    }

    @Test
    public void diagnosticsDoNotPrintEnvironmentOrArguments() {
        ProjectFixture app = docker(BASE
                + "ENV JAVA_OPTS=-Dexample=omit-this\nENTRYPOINT java -Dexample=omit-this -jar app.jar");
        for (Violation issue : List.of(app.check(new JavaOptsNotAppliedRule()).getFirst(),
                app.check(new DockerShellFormEntrypointRule()).getFirst(),
                app.check(new JvmWithoutExitOnOutOfMemoryRule()).getFirst())) {
            assertThat(issue.message()).doesNotContain("omit-this");
        }
    }

    private ProjectFixture docker(String dockerfile) {
        return new ProjectFixture(dir).write("Dockerfile", dockerfile);
    }

    @Test
    public void combinedLaunchPointsToTheFileThatContainsTheBadArgument() {
        ProjectFixture app = docker(BASE + "ENTRYPOINT [\"java\"]\n").write("compose.yaml", """
                services:
                  orders:
                    build: .
                    command: ["$$JAVA_OPTS", "-jar", "app.jar"]
                """);
        assertThat(app.lines(new DockerLiteralJavaOptionRule())).containsExactly("compose.yaml:4");
        assertThat(app.check(new JvmWithoutExitOnOutOfMemoryRule())).isEmpty();
    }

    @Test
    public void shortLivedInitializationIsLessCertainThanTheMainProcess() {
        ProjectFixture app = new ProjectFixture(dir).write("pod.yaml", """
                apiVersion: v1
                kind: Pod
                metadata: {name: orders}
                spec:
                  initContainers:
                    - name: migrate
                      image: migrator:1
                      command: ["java", "-jar", "once.jar"]
                  containers:
                    - name: orders
                      image: orders:1
                      command: ["java", "-jar", "app.jar"]
                """);
        List<Violation> results = app.check(new JvmWithoutExitOnOutOfMemoryRule());
        assertThat(results).filteredOn(issue -> issue.line() == 8).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.SUSPICION);
        assertThat(results).filteredOn(issue -> issue.line() == 12).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.PROBABLE);
    }
}
