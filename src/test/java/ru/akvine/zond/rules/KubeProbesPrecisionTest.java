package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.KubernetesInitContainerProbeRule;
import ru.akvine.zond.rules.logical.KubernetesNoProbesRule;
import ru.akvine.zond.rules.logical.KubernetesPreStopDelayRule;
import ru.akvine.zond.rules.logical.KubernetesProbeActionRule;
import ru.akvine.zond.rules.logical.KubernetesProbeCommandRule;
import ru.akvine.zond.rules.logical.KubernetesProbeHttpRule;
import ru.akvine.zond.rules.logical.KubernetesProbePortRule;
import ru.akvine.zond.rules.logical.KubernetesProbeSuccessThresholdRule;
import ru.akvine.zond.rules.logical.KubernetesProbeTerminationRule;
import ru.akvine.zond.rules.logical.KubernetesProbeTimingRule;
import ru.akvine.zond.rules.logical.UnresolvedKubernetesProbePortRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class KubeProbesPrecisionTest {
    private static final String POD = """
            @@pod.yml
            apiVersion: v1
            kind: Pod
            spec:
              containers:
                - name: app
                  ports: [{name: http, containerPort: 8080}]
            """;

    @Test
    public void defaultsAndExplicitNullAreDifferentFromAnEmptyProbe() {
        KubernetesProbeActionRule action = new KubernetesProbeActionRule();
        assertThat(action.checkContext(pod("readinessProbe: null"))).isEmpty();
        assertThat(action.checkContext(pod("startupProbe: {}"))).hasSize(1);
        assertThat(action.checkContext(pod("readinessProbe: {periodSeconds: 30}"))).hasSize(1);
        assertThat(action.checkContext(pod(
                "livenessProbe: {httpGet: {port: 80}, tcpSocket: {port: 80}}"))).hasSize(1);
        assertThat(action.checkContext(pod("livenessProbe: {httpGet: {port: 80}, exec: null}"))).isEmpty();
        ScanContext context = sample("""
                @@deploy.yaml
                kind: Deployment
                apiVersion: apps/v1
                spec:
                  template:
                    spec:
                      containers:
                        - name: web
                          readinessProbe: null
                          livenessProbe: {httpGet: {port: 80}}
                """);
        assertThat(new KubernetesNoProbesRule().checkContext(context)).singleElement()
                .satisfies(v -> assertThat(v.message()).contains("readinessProbe"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "65536", "1.5", "'8080'", "''", "'UPPER'", "'two--hyphens'",
            "abcdefghijklmnop", "-api", "api-", "false", "api_port"})
    public void validatesPortTypeBeforeResolvingName(String invalid) {
        ScanContext context = pod("readinessProbe: {httpGet: {port: " + invalid + "}}");
        assertThat(new KubernetesProbePortRule().checkContext(context)).extracting(Violation::line).containsExactly(7);
        assertThat(new UnresolvedKubernetesProbePortRule().checkContext(context)).isEmpty();
    }

    @Test
    public void grpcRequiresAnIntegerButTcpAndHttpMayUseNamesInTheSameContainer() {
        ScanContext context = sample(POD + """
                      livenessProbe: {tcpSocket: {port: admin}}
                      readinessProbe: {httpGet: {port: http}}
                      startupProbe: {grpc: {port: http}}
                    - name: registry
                      ports: [{name: admin, containerPort: 9090}]
                """);
        assertThat(new UnresolvedKubernetesProbePortRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(7);
        assertThat(new KubernetesProbePortRule().checkContext(context)).extracting(Violation::line).containsExactly(9);
        assertThat(new KubernetesProbePortRule().checkContext(pod(
                "startupProbe: {grpc: {port: 65535}}"))).isEmpty();
    }

    @Test
    public void defaultsPrecedeValidationAndReadinessMayRequireConsecutiveSuccesses() {
        ScanContext context = pod("""
                startupProbe: {tcpSocket: {port: 80}, periodSeconds: 0, successThreshold: 0}
                readinessProbe: {tcpSocket: {port: 80}, successThreshold: 3, terminationGracePeriodSeconds: 5}
                livenessProbe: {tcpSocket: {port: 80}, successThreshold: 2, failureThreshold: 0}
                """);
        assertThat(new KubernetesProbeTimingRule().checkContext(context)).isEmpty();
        assertThat(new KubernetesProbeSuccessThresholdRule().checkContext(context))
                .extracting(Violation::line).containsExactly(9);
        assertThat(new KubernetesProbeTerminationRule().checkContext(context))
                .extracting(Violation::line).containsExactly(8);
        ScanContext invalid = pod("""
                readinessProbe:
                  timeoutSeconds: -1
                  periodSeconds: '1'
                  initialDelaySeconds: 2147483648
                  httpGet: {port: 80}
                """);
        assertThat(new KubernetesProbeTimingRule().checkContext(invalid))
                .extracting(Violation::line).containsExactlyInAnyOrder(8, 9, 10);
    }

    @Test
    public void validatesCommandsAndHeaderNamesWithoutPrintingTheirValues() {
        ScanContext context = pod("""
                readinessProbe:
                  httpGet:
                    port: 80
                    scheme: http
                    httpHeaders: [{name: bad header, value: should-not-be-printed}]
                livenessProbe: {exec: {command: []}}
                startupProbe: {exec: {command: [check, -v]}}
                """);
        assertThat(new KubernetesProbeCommandRule().checkContext(context)).hasSize(1);
        assertThat(new KubernetesProbeHttpRule().checkContext(context)).hasSize(2)
                .allSatisfy(v -> assertThat(v.message()).doesNotContain("should-not-be-printed"));
    }

    @Test
    public void allowsStartupAndLifecycleOnRestartableSidecars() {
        String source = POD + """
                  initContainers:
                    - name: monitor
                      startupProbe: {grpc: {port: 4317}}
                      lifecycle: {preStop: {sleep: {seconds: 1}}}
                """;
        KubernetesInitContainerProbeRule rule = new KubernetesInitContainerProbeRule();
        assertThat(rule.checkContext(sample(source))).hasSize(2);
        assertThat(rule.checkContext(sample(source + "      restartPolicy: Always\n"))).isEmpty();
    }

    @Test
    public void onlyCountsKnownSleepTimeInTerminationBudget() {
        KubernetesPreStopDelayRule delay = new KubernetesPreStopDelayRule();
        assertThat(delay.checkContext(pod("lifecycle: {preStop: {sleep: {seconds: 30}}}"))).hasSize(1);
        assertThat(delay.checkContext(pod("lifecycle: {preStop: {sleep: {seconds: 29}}}"))).isEmpty();
        assertThat(delay.checkContext(pod("lifecycle: {preStop: {exec: {command: [/bin/sleep, 1m]}}}"))).hasSize(1);
        assertThat(delay.checkContext(pod("lifecycle: {preStop: {exec: {command: [sh, -c, 'sleep 30.1']}}}")))
                .hasSize(1);
        assertThat(delay.checkContext(pod("lifecycle: {preStop: {exec: {command: [sh, -c, 'echo sleep 90']}}}")))
                .isEmpty();
        assertThat(delay.checkContext(pod("lifecycle: {preStop: {exec: {command: [sleep, '$DELAY']}}}")))
                .isEmpty();
    }

    private ScanContext pod(String body) {
        return sample(POD + body.indent(6));
    }
}
