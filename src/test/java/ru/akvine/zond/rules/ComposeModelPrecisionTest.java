package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ComposeAdditionalContextRule;
import ru.akvine.zond.rules.logical.ComposeBuildPlatformRule;
import ru.akvine.zond.rules.logical.ComposeDependencyConditionRule;
import ru.akvine.zond.rules.logical.ComposeDependencyCycleRule;
import ru.akvine.zond.rules.logical.ComposeDisabledHealthDependencyRule;
import ru.akvine.zond.rules.logical.ComposeInconsistentLimitsRule;
import ru.akvine.zond.rules.logical.ComposeMemoryFormatRule;
import ru.akvine.zond.rules.logical.ComposeMissingServiceRule;
import ru.akvine.zond.rules.logical.ComposeReplicatedContainerNameRule;
import ru.akvine.zond.rules.logical.ComposeRequiredProfileRule;
import ru.akvine.zond.rules.logical.ComposeServiceSourceRule;
import ru.akvine.zond.rules.logical.ComposeUndefinedNetworkRule;
import ru.akvine.zond.rules.logical.ComposeUndefinedObjectRule;
import ru.akvine.zond.rules.logical.ComposeUndefinedVolumeRule;
import ru.akvine.zond.rules.logical.ComposeVariableInterpolationRule;
import ru.akvine.zond.rules.logical.JavaOptsNotAppliedRule;
import ru.akvine.zond.rules.resources.ComposeHeapExceedsMemoryRule;
import ru.akvine.zond.rules.resources.ComposeHeapOrderRule;
import ru.akvine.zond.rules.resources.ComposeHeapWithoutHeadroomRule;
import ru.akvine.zond.rules.support.deployment.ComposeResources;

import java.math.BigDecimal;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class ComposeModelPrecisionTest {
    @TempDir
    private Path dir;

    @ParameterizedTest
    @CsvSource({"1g,1073741824", "512MiB,536870912", "1.5 GB,1610612736", "0.5m,524288", ".25g,268435456",
            "4kiB,4096", "65536B,65536", "1e6,1000000", "16,16", "2t,2199023255552"})
    public void memoryMatchesComposeBinaryUnits(String value, long expected) {
        assertThat(ComposeResources.bytes(value)).contains(BigDecimal.valueOf(expected));
    }

    @ParameterizedTest
    @ValueSource(strings = {"128Mi", "1Gi", "1.2.3G", "10MB ", "128  MB", "1E", "-2m", "64Ki", "1GBps"})
    public void invalidUnitsAndKubernetesQuantitiesAreRejected(String value) {
        assertThat(ComposeResources.bytes(value)).isEmpty();
    }

    @Test
    public void placeholdersDoNotImplyFailures() {
        ProjectFixture app = yaml("""
                services:
                  orders:
                    image: ${IMAGE}
                    mem_limit: ${LIMIT:-64m}
                    platform: ${ARCH}
                    build:
                      platforms: [linux/arm64]
                    volumes: ["${DATA:-./files}:/tmp"]
                    depends_on: ["${DB}"]
                """);
        assertThat(app.check(new ComposeMemoryFormatRule())).isEmpty();
        assertThat(app.check(new ComposeServiceSourceRule())).isEmpty();
        assertThat(app.check(new ComposeBuildPlatformRule())).isEmpty();
        assertThat(app.check(new ComposeUndefinedVolumeRule())).isEmpty();
        assertThat(app.check(new ComposeMissingServiceRule())).isEmpty();
    }

    @Test
    public void profilesAreCheckedForEachWayToStartTheDependentService() {
        String both = """
                services:
                  app:
                    image: app:1
                    profiles: [a, b]
                    depends_on:
                      worker: {condition: service_started}
                  worker:
                    image: worker:1
                    profiles: [a]
                """;
        ProjectFixture app = yaml(both);
        assertThat(app.check(new ComposeRequiredProfileRule())).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("профилем b"));
        assertThat(app.check(new ComposeMissingServiceRule())).isEmpty();
        app.write("compose.yaml", both.replace("service_started}", "service_started, required: false}"));
        assertThat(app.check(new ComposeRequiredProfileRule())).isEmpty();
        app.write("compose.yaml", both.replace("profiles: [a]", "profiles: [a, b]"));
        assertThat(app.check(new ComposeRequiredProfileRule())).isEmpty();
    }

    @Test
    public void optionalProfileDoesNotInventAMissingService() {
        ProjectFixture app = yaml("""
                services:
                  api:
                    image: api:1
                    depends_on:
                      cache: {condition: service_started, required: false}
                """);
        assertThat(app.lines(new ComposeMissingServiceRule())).containsExactly("compose.yaml:5");
        assertThat(app.check(new ComposeRequiredProfileRule())).isEmpty();
    }

    @Test
    public void partialFilesAndOverridesMustNotBeTreatedAsCompleteProjects() {
        String partial = """
                services:
                  api:
                    depends_on: [worker]
                    networks: [external]
                    volumes: ['data:/data']
                    configs: [shared]
                """;
        ProjectFixture app = new ProjectFixture(dir).write("compose.override.yml", partial);
        app.write("compose.yaml", "services:\n  api:\n    image: app:1\n    depends_on: [worker]\n");
        app.write("docker-compose.yml", "include: [base.yml]\n" + partial);
        assertThat(app.check(new ComposeServiceSourceRule())).isEmpty();
        assertThat(app.check(new ComposeUndefinedNetworkRule())).isEmpty();
        assertThat(app.check(new ComposeUndefinedVolumeRule())).isEmpty();
        assertThat(app.check(new ComposeUndefinedObjectRule())).isEmpty();
        assertThat(app.check(new ComposeMissingServiceRule())).isEmpty();
    }

    @Test
    public void serviceGraphIncludesTransitiveReferencesAndSelfLoops() {
        ProjectFixture app = yaml("""
                services:
                  api: {image: 'api:1', depends_on: [worker]}
                  worker: {image: 'job:1', depends_on: {db: {condition: service_started}}}
                  db: {image: 'db:1', depends_on: [api]}
                  task: {image: 'tasks:1', depends_on: [task]}
                """);
        assertThat(app.check(new ComposeDependencyCycleRule())).hasSize(2);
        assertThat(app.check(new ComposeDependencyConditionRule())).isEmpty();
        assertThat(app.check(new ComposeMissingServiceRule())).isEmpty();
    }

    @Test
    public void buildTargetMayDisableChecksInheritedByAService() {
        String model = """
                services:
                  api:
                    image: api:1
                    depends_on:
                      local: {condition: service_healthy}
                      external: {condition: service_healthy}
                  local:
                    build: {context: ., target: server}
                  external: {image: 'db:1'}
                """;
        ProjectFixture app = yaml(model).write("Dockerfile", """
                FROM busybox:1 AS base
                HEALTHCHECK NONE
                FROM base AS server
                FROM server AS debug
                HEALTHCHECK CMD true
                """);
        assertThat(app.lines(new ComposeDisabledHealthDependencyRule())).containsExactly("compose.yaml:5");
        app.write("compose.yaml", model.replace("target: server", "target: debug"));
        assertThat(app.check(new ComposeDisabledHealthDependencyRule())).isEmpty();
        app.write("compose.yaml", model.replace("service_healthy}", "service_healthy, required: false}"));
        assertThat(app.check(new ComposeDisabledHealthDependencyRule())).isEmpty();
    }

    @Test
    public void namedResourcesAndBindMountsHaveDifferentNamespaces() {
        ProjectFixture app = yaml("""
                services:
                  api:
                    image: api:1
                    volumes:
                      - './data:/data'
                      - '/tmp:/tmp'
                      - 'C:/store:/store'
                      - '/cache'
                      - 'files:/files:ro'
                      - {type: bind, source: '../input', target: /input}
                      - {type: volume, source: shared, target: /other}
                    networks: [default, public-net]
                    configs: [{source: serviceconf, target: conf}]
                volumes: {files: {external: true}}
                networks: {public-net: {}}
                configs: {serviceconf: {external: true}}
                """);
        assertThat(app.lines(new ComposeUndefinedVolumeRule())).containsExactly("compose.yaml:11");
        assertThat(app.check(new ComposeUndefinedNetworkRule())).isEmpty();
        assertThat(app.check(new ComposeUndefinedObjectRule())).isEmpty();
    }

    @Test
    public void buildableServicesMayBeUsedAsAdditionalContexts() {
        ProjectFixture app = yaml("""
                services:
                  worker: {build: .}
                  db: {image: 'db:1'}
                  api:
                    build:
                      additional_contexts:
                        - "workspace=service:worker"
                        - "data=service:db"
                        - "assets=./static"
                """);
        assertThat(app.lines(new ComposeAdditionalContextRule())).containsExactly("compose.yaml:8");
    }

    @Test
    public void equivalentLimitsAndImplicitZeroAreComparedPerService() {
        ProjectFixture app = yaml("""
                services:
                  good:
                    image: app:1
                    mem_limit: 1g
                    cpus: '1.00'
                    deploy: {resources: {limits: {memory: 1024m, cpus: 1}}}
                  bad:
                    image: app:1
                    mem_limit: 128m
                    deploy: {resources: {limits: {cpus: 1}}}
                  replicas:
                    image: batch:1
                    container_name: shared
                    deploy: {replicas: 2}
                """);
        assertThat(app.lines(new ComposeInconsistentLimitsRule())).containsExactly("compose.yaml:9");
        assertThat(app.lines(new ComposeReplicatedContainerNameRule())).containsExactly("compose.yaml:13");
    }

    @Test
    public void heapUsesEffectiveFlagsAndDistinguishesLackOfHeadroom() {
        ProjectFixture app = yaml("""
                services:
                  small:
                    image: shop:1
                    mem_limit: 256m
                    entrypoint: [java, -Xmx512m, -jar, app.jar]
                  equal:
                    image: shop:1
                    mem_limit: 1GB
                    environment: [JAVA_TOOL_OPTIONS=-Xmx1024m]
                  safe:
                    image: shop:1
                    mem_limit: 512m
                    environment: {_JAVA_OPTIONS: '-Xmx128m'}
                    entrypoint: [java, -Xmx1g, -jar, app.jar, -Xmx2g]
                  inversion:
                    image: shop:1
                    environment: {JDK_JAVA_OPTIONS: '-Xms512m -Xmx128m'}
                """);
        assertThat(app.lines(new ComposeHeapExceedsMemoryRule())).containsExactly("compose.yaml:4");
        assertThat(app.check(new ComposeHeapWithoutHeadroomRule())).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.SUSPICION);
        assertThat(app.check(new ComposeHeapOrderRule())).hasSize(1);
    }

    @Test
    public void hostAndContainerInterpolationAreDifferent() {
        String service = """
                services:
                  orders:
                    image: orders:1
                    environment: {JAVA_OPTS: -Xmx256m}
                    command: [sh, -c, 'exec java $JAVA_OPTS -jar orders.jar']
                """;
        ProjectFixture app = yaml(service);
        assertThat(app.lines(new ComposeVariableInterpolationRule())).containsExactly("compose.yaml:5");
        assertThat(app.check(new JavaOptsNotAppliedRule())).isEmpty();
        app.write("compose.yaml", service.replace("$JAVA_OPTS", "$$JAVA_OPTS"));
        assertThat(app.check(new ComposeVariableInterpolationRule())).isEmpty();
        assertThat(app.check(new JavaOptsNotAppliedRule())).isEmpty();
    }

    private ProjectFixture yaml(String content) {
        return new ProjectFixture(dir).write("compose.yaml", content);
    }
}
