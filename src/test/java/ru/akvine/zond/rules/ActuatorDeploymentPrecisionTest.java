package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ActuatorAdditionalPathRule;
import ru.akvine.zond.rules.logical.ActuatorProbePathRule;
import ru.akvine.zond.rules.logical.ActuatorProbePortRule;
import ru.akvine.zond.rules.logical.ActuatorProbePurposeRule;
import ru.akvine.zond.rules.logical.DisabledActuatorProbeRule;
import ru.akvine.zond.rules.logical.ExternalLivenessDependencyRule;
import ru.akvine.zond.rules.resources.ShutdownTimeoutMismatchRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class ActuatorDeploymentPrecisionTest {
    private static final String APP = """
            @@src/main/resources/application.properties
            spring.application.name=orders
            """;
    private static final String BOOT = """
            @@build.gradle
            plugins { id 'org.springframework.boot' version '3.4.3' }
            """;
    private static final String DEPLOYMENT = """
            @@deploy.yml
            apiVersion: apps/v1
            kind: Deployment
            metadata: {name: orders}
            spec:
              replicas: 3
              template:
                spec:
                  terminationGracePeriodSeconds: 30
                  containers:
                    - name: orders
                      ports: [{name: app, containerPort: 8080}, {name: admin, containerPort: 9000}]
                      livenessProbe:
                        httpGet: {path: /actuator/health/liveness, port: app}
            """;

    @Test
    public void alignsProbesWithTheBoundServerAndEndpointMappings() {
        String config = APP + "management.server.port=9000\nserver.servlet.context-path=/orders\n";
        ActuatorProbePortRule port = new ActuatorProbePortRule();
        ActuatorProbePathRule path = new ActuatorProbePathRule();
        assertThat(port.checkContext(sample(config + DEPLOYMENT))).hasSize(1);
        String admin = DEPLOYMENT.replace("port: app", "port: admin");
        assertThat(port.checkContext(sample(config + admin))).isEmpty();
        assertThat(path.checkContext(sample(config + admin))).isEmpty();
        String changed = config + """
                management.server.base-path=/internal
                management.endpoints.web.base-path=/monitor
                management.endpoints.web.path-mapping.health=state
                """;
        assertThat(path.checkContext(sample(changed + admin))).singleElement()
                .satisfies(v -> assertThat(v.message()).contains("/internal/monitor/state/liveness"));
        assertThat(path.checkContext(sample(changed + admin.replace("/actuator/health",
                "/internal/monitor/state")))).isEmpty();
    }

    @Test
    public void startupMayCheckLivenessAndASeparateMainServerAliasUsesItsOwnPort() {
        String config = APP + """
                management.server.port=9000
                management.endpoint.health.probes.add-additional-paths=true
                """;
        String main = DEPLOYMENT.replace("/actuator/health/liveness", "/livez");
        ActuatorProbePurposeRule purpose = new ActuatorProbePurposeRule();
        ActuatorProbePortRule port = new ActuatorProbePortRule();
        assertThat(purpose.checkContext(sample(config + main.replace("/livez", "/readyz")))).hasSize(1);
        assertThat(purpose.checkContext(sample(config + main.replace("livenessProbe", "startupProbe")))).isEmpty();
        assertThat(port.checkContext(sample(config + main))).isEmpty();
        assertThat(port.checkContext(sample(config + main.replace("port: app", "port: admin")))).hasSize(1);
        assertThat(port.checkContext(sample(config + main.replace("/livez", "/unrelated")))).isEmpty();
    }

    @Test
    public void disablingAutomaticProbesDoesNotRemoveAnExplicitGroup() {
        DisabledActuatorProbeRule disabled = new DisabledActuatorProbeRule();
        String setting = APP + "management.endpoint.health.probes.enabled=false\n";
        assertThat(disabled.checkContext(sample(setting + DEPLOYMENT))).hasSize(1);
        assertThat(disabled.checkContext(sample(setting
                + "management.endpoint.health.group.liveness.include=livenessState\n" + DEPLOYMENT))).isEmpty();
        assertThat(disabled.checkContext(sample(APP
                + "management.endpoints.web.exposure.exclude=health,env\n" + DEPLOYMENT))).hasSize(1);
        assertThat(disabled.checkContext(sample(APP
                + "management.endpoints.web.exposure.include=health,info\n" + DEPLOYMENT))).isEmpty();
    }

    @Test
    public void livenessIncludesOnlyActualMembersAndHandlesIndexedLists() {
        ExternalLivenessDependencyRule external = new ExternalLivenessDependencyRule();
        String group = "management.endpoint.health.group.liveness.";
        String value = APP + group + "include=livenessState,db\n";
        assertThat(external.checkContext(sample(value))).hasSize(1);
        assertThat(external.checkContext(sample(value + group + "exclude=db\n"))).isEmpty();
        assertThat(external.checkContext(sample(value + "management.health.db.enabled=false\n"))).isEmpty();
        assertThat(external.checkContext(sample(value.replace("liveness", "readiness")))).isEmpty();
        assertThat(external.checkContext(sample(value.replace("application.properties",
                "application-dev.properties")))).isEmpty();
        assertThat(external.checkContext(sample(APP + group + "include[0]=livenessState\n"
                + group + "include[1]=redis\n"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"server:/api/live", "management:probe/status", "server:", "/livez", "server:/x:y"})
    public void rejectsOnlyUnbindableAdditionalPath(String alias) {
        ActuatorAdditionalPathRule rule = new ActuatorAdditionalPathRule();
        String key = APP + "management.endpoint.health.group.liveness.additional-path=";
        assertThat(rule.checkContext(sample(key + alias))).hasSize(1);
        assertThat(rule.checkContext(sample(key + "server:/healthz"))).isEmpty();
        assertThat(rule.checkContext(sample(key + "custom:/healthz"))).isEmpty();
    }

    @Test
    public void shutdownAccountsForPreStopTimeButDoesNotDoubleReportExhaustion() {
        ShutdownTimeoutMismatchRule rule = new ShutdownTimeoutMismatchRule();
        String setting = APP + "server.shutdown=graceful\nspring.lifecycle.timeout-per-shutdown-phase=PT25S\n";
        String pod = DEPLOYMENT + "          lifecycle: {preStop: {sleep: {seconds: 6}}}\n";
        assertThat(rule.checkContext(sample(setting + pod))).singleElement()
                .satisfies(v -> assertThat(v.message()).contains("24000", "25000"));
        assertThat(rule.checkContext(sample(setting + pod.replace("seconds: 6", "seconds: 5")))).isEmpty();
        assertThat(rule.checkContext(sample(setting + pod.replace("seconds: 6", "seconds: 30")))).isEmpty();
        assertThat(rule.checkContext(sample(setting + pod.replace("replicas: 3", "replicas: 0")))).isEmpty();
        assertThat(rule.checkContext(sample(setting.replace("graceful", "immediate") + pod))).isEmpty();
        assertThat(rule.checkContext(sample(BOOT + APP + "server.port=8080\n" + pod))).hasSize(1);
    }

    @Test
    public void aSharedManifestDoesNotLeakTimeoutBetweenServicesOrSidecars() {
        String config = """
                @@orders/src/main/resources/application.properties
                spring.application.name=orders
                spring.lifecycle.timeout-per-shutdown-phase=40s
                @@gateway/src/main/resources/application.properties
                spring.application.name=gateway
                spring.lifecycle.timeout-per-shutdown-phase=2s
                """;
        String manifests = DEPLOYMENT + """
                        - name: logging
                          lifecycle: {preStop: {sleep: {seconds: 25}}}
                ---
                """ + DEPLOYMENT.substring(DEPLOYMENT.indexOf('\n') + 1).replace("orders", "gateway");
        ShutdownTimeoutMismatchRule rule = new ShutdownTimeoutMismatchRule();
        assertThat(rule.checkContext(sample(config + manifests))).singleElement()
                .satisfies(v -> assertThat(v.message()).contains("orders").doesNotContain("gateway", "logging"));
        assertThat(rule.checkContext(sample(config.replace("40s", "1s") + manifests))).isEmpty();
        assertThat(rule.checkContext(sample(config.replace("gateway", "orders") + manifests))).isEmpty();
    }

    @Test
    public void respectsActiveProfileAndContainerOverrideOrSkipsUnknownValues() {
        ActuatorProbePortRule rule = new ActuatorProbePortRule();
        String configs = APP + """
                management.server.port=9000
                @@src/main/resources/application-prod.properties
                management.server.port=8080
                """;
        assertThat(rule.checkContext(sample(configs + DEPLOYMENT))).isEmpty();
        String activate = "          env: [{name: SPRING_PROFILES_ACTIVE, value: prod}]\n";
        assertThat(rule.checkContext(sample(configs + DEPLOYMENT + activate))).isEmpty();
        assertThat(rule.checkContext(sample(configs.replace("port=8080", "port=8500")
                + DEPLOYMENT + activate))).hasSize(1);
        String explicit = "          env: [{name: MANAGEMENT_SERVER_PORT, value: '8080'}]\n";
        assertThat(rule.checkContext(sample(APP + "management.server.port=9000\n" + DEPLOYMENT + explicit)))
                .isEmpty();
        assertThat(rule.checkContext(sample(APP + DEPLOYMENT + explicit.replace("'8080'", "'9000'")))).hasSize(1);
        assertThat(rule.checkContext(sample(APP + "management.server.port=9000\n" + DEPLOYMENT
                + "          envFrom: [{configMapRef: {name: external}}]\n"))).isEmpty();
    }
}
