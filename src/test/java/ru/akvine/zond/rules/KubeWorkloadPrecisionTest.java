package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.KubernetesAutoscalerMetricRule;
import ru.akvine.zond.rules.logical.KubernetesContainerPortRule;
import ru.akvine.zond.rules.logical.KubernetesCronConcurrencyRule;
import ru.akvine.zond.rules.logical.KubernetesCronScheduleRule;
import ru.akvine.zond.rules.logical.KubernetesCronTimeZoneRule;
import ru.akvine.zond.rules.logical.KubernetesDeploymentProgressRule;
import ru.akvine.zond.rules.logical.KubernetesHostPortRule;
import ru.akvine.zond.rules.logical.KubernetesJobSettingsRule;
import ru.akvine.zond.rules.logical.KubernetesMountPathRule;
import ru.akvine.zond.rules.logical.KubernetesPodRestartRule;
import ru.akvine.zond.rules.logical.KubernetesRolloutBudgetRule;
import ru.akvine.zond.rules.logical.KubernetesSelectorExpressionRule;
import ru.akvine.zond.rules.logical.KubernetesSelectorMismatchRule;
import ru.akvine.zond.rules.logical.KubernetesServicePortsRule;
import ru.akvine.zond.rules.logical.KubernetesServiceTargetPortRule;
import ru.akvine.zond.rules.logical.KubernetesVolumeReferenceRule;
import ru.akvine.zond.rules.resources.KubernetesAutoscalerRequestsRule;
import ru.akvine.zond.rules.resources.KubernetesPodLimitRule;
import ru.akvine.zond.rules.resources.KubernetesPodRequestRule;
import ru.akvine.zond.rules.support.deployment.KubeCron;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class KubeWorkloadPrecisionTest {
    @TempDir
    private Path dir;

    @ParameterizedTest
    @ValueSource(strings = {"0 2 * * *", "15-30/5 3,5 * jan mon-fri", "0 0 ? * MON", "*/90 1 1-7 * 5",
            "0 0 * * SUN", "@annually", "@daily", "@midnight", "@every 1h30m", "@every 500ms"})
    public void standardCronHasFiveFields(String expression) {
        assertThat(KubeCron.valid(expression)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0 15 2 * * *", "1 24 * * *", "5 2 * * 7", "60 * * * *", "0 0 */0 * *",
            "0 0 15-1 * *", "0 0 * JAN SUN-SATx", "TZ=UTC 0 2 * * *", "@invalid", "@every 5d"})
    public void rejectsWrongDialectRangesAndIntervals(String expression) {
        assertThat(KubeCron.valid(expression)).isFalse();
    }

    @Test
    public void regularInitContainersAreSequentialAndSidecarsRemain() {
        String pod = """
                apiVersion: v1
                kind: Pod
                metadata: {name: shop}
                spec:
                  resources: {requests: {memory: 320Mi}}
                  initContainers:
                    - name: first
                      image: init:1
                      resources: {requests: {memory: 220Mi}}
                    - name: side
                      restartPolicy: Always
                      image: side:1
                      resources: {requests: {memory: 64Mi}}
                    - name: second
                      image: init:1
                      resources: {requests: {memory: 256Mi}}
                  containers:
                    - name: app
                      image: app:1
                      resources: {requests: {memory: 200Mi}}
                """;
        ProjectFixture app = manifest(pod);
        assertThat(app.check(new KubernetesPodRequestRule())).isEmpty();
        app.write("k8s/shop.yaml", pod.replace("320Mi", "319Mi"));
        assertThat(app.lines(new KubernetesPodRequestRule())).containsExactly("shop.yaml:5");
        app.write("k8s/shop.yaml", pod.replace("320Mi", "319Mi").replace("restartPolicy: Always", ""));
        assertThat(app.check(new KubernetesPodRequestRule())).isEmpty();
    }

    @Test
    public void limitsApplyToEachContainerSeparatelyAndRequestsAreSummed() {
        String pod = """
                apiVersion: v1
                kind: Pod
                metadata: {name: shop}
                spec:
                  resources: {limits: {cpu: "1"}, requests: {cpu: 800m}}
                  containers:
                    - {name: app, image: 'app:1', resources: {limits: {cpu: 800m}, requests: {cpu: 250m}}}
                    - {name: log, image: 'log:1', resources: {limits: {cpu: 750m}, requests: {cpu: 550m}}}
                """;
        ProjectFixture app = manifest(pod);
        assertThat(app.check(new KubernetesPodRequestRule())).isEmpty();
        assertThat(app.check(new KubernetesPodLimitRule())).isEmpty();
        app.write("k8s/shop.yaml", pod.replace("750m", "1100m").replace("550m", "551m"));
        assertThat(app.lines(new KubernetesPodRequestRule())).containsExactly("shop.yaml:5");
        assertThat(app.lines(new KubernetesPodLimitRule())).containsExactly("shop.yaml:8");
    }

    @Test
    public void statefulSetMaySupplyVolumeFromClaimTemplate() {
        String set = """
                apiVersion: apps/v1
                kind: StatefulSet
                metadata: {name: cache}
                spec:
                  serviceName: cache
                  selector: {matchLabels: {app: cache}}
                  volumeClaimTemplates:
                    - metadata: {name: files}
                      spec: {accessModes: [ReadWriteOnce], resources: {requests: {storage: 1Gi}}}
                  template:
                    metadata: {labels: {app: cache}}
                    spec:
                      containers:
                        - name: cache
                          image: cache:1
                          volumeMounts:
                            - {name: files, mountPath: /data}
                            - {name: files, mountPath: /index, subPath: indexes}
                """;
        ProjectFixture app = manifest(set);
        assertThat(app.check(new KubernetesVolumeReferenceRule())).isEmpty();
        assertThat(app.check(new KubernetesMountPathRule())).isEmpty();
        app.write("k8s/shop.yaml", set.replace("name: files, mountPath: /index", "name: missing, mountPath: /data"));
        assertThat(app.lines(new KubernetesVolumeReferenceRule())).containsExactly("shop.yaml:18");
        assertThat(app.lines(new KubernetesMountPathRule())).containsExactly("shop.yaml:18");
    }

    @Test
    public void portsAreUniqueWithinContainerAndHostPortIsSharedAcrossRunningContainers() {
        String pod = """
                apiVersion: v1
                kind: Pod
                metadata: {name: router}
                spec:
                  containers:
                    - name: api
                      image: app:1
                      ports: [{name: http, containerPort: 80, hostPort: 8080}]
                    - name: grpc
                      image: app:1
                      ports: [{name: http, containerPort: 90, hostPort: 8080, protocol: UDP}]
                  initContainers:
                    - name: verify
                      image: cli:1
                      ports: [{name: http, containerPort: 80, hostPort: 8080}]
                """;
        ProjectFixture app = manifest(pod);
        assertThat(app.check(new KubernetesContainerPortRule())).isEmpty();
        assertThat(app.check(new KubernetesHostPortRule())).isEmpty();
        app.write("k8s/shop.yaml", pod.replace("protocol: UDP", "protocol: TCP"));
        assertThat(app.lines(new KubernetesHostPortRule())).containsExactly("shop.yaml:11");
    }

    private static final String DEPLOYMENT = """
            apiVersion: apps/v1
            kind: Deployment
            metadata: {name: shop, namespace: east}
            spec:
              selector: {matchLabels: {app: shop}}
              template:
                metadata: {labels: {app: shop, env: prod}}
                spec:
                  containers:
                    - name: app
                      image: app:1
                      ports: [{name: http, containerPort: 8080}]
                      resources: {limits: {cpu: "1"}}
                    - name: log
                      image: log:1
            """;

    @Test
    public void selectorComparesAllTermsAndMissingNegativeMatches() {
        String deploy = DEPLOYMENT.replace("{matchLabels: {app: shop}}", """
                {matchLabels: {app: shop}, matchExpressions: [{key: region, operator: NotIn, values: [west]}]}
                """.trim());
        ProjectFixture app = manifest(deploy);
        assertThat(app.check(new KubernetesSelectorMismatchRule())).isEmpty();
        app.write("k8s/shop.yaml", deploy.replace("NotIn", "In"));
        assertThat(app.lines(new KubernetesSelectorMismatchRule())).containsExactly("shop.yaml:5");
        app.write("k8s/shop.yaml", deploy.replace("NotIn", "Exists"));
        assertThat(app.check(new KubernetesSelectorExpressionRule())).hasSize(1);
        assertThat(app.check(new KubernetesSelectorMismatchRule())).isEmpty();
    }

    @Test
    public void rollingStrategyAndProgressUseControllerSpecificDefaults() {
        String deploy = DEPLOYMENT + """
                  strategy:
                    type: RollingUpdate
                    rollingUpdate: {maxUnavailable: 1, maxSurge: 1}
                  minReadySeconds: 600
                """;
        ProjectFixture app = manifest(deploy);
        assertThat(app.check(new KubernetesRolloutBudgetRule())).isEmpty();
        assertThat(app.check(new KubernetesDeploymentProgressRule())).hasSize(1);
        String daemon = deploy.replace("Deployment", "DaemonSet").replace("strategy:", "updateStrategy:");
        app.write("k8s/shop.yaml", daemon);
        assertThat(app.check(new KubernetesRolloutBudgetRule())).hasSize(1);
        assertThat(app.check(new KubernetesDeploymentProgressRule())).isEmpty();
        app.write("k8s/shop.yaml", deploy.replace("maxSurge: 1", "maxSurge: 125%")
                .replace("minReadySeconds: 600", "minReadySeconds: 599"));
        assertThat(app.check(new KubernetesRolloutBudgetRule())).isEmpty();
        assertThat(app.check(new KubernetesDeploymentProgressRule())).isEmpty();
    }

    @Test
    public void referencesRequireTheSameNamespaceAndProtocol() {
        String service = """
                apiVersion: v1
                kind: Service
                metadata: {name: api, namespace: west}
                spec:
                  selector: {app: shop, env: prod}
                  ports: [{port: 80, targetPort: http, protocol: UDP}]
                """;
        ProjectFixture app = manifest(DEPLOYMENT).write("k8s/service.yaml", service);
        assertThat(app.check(new KubernetesServiceTargetPortRule())).isEmpty();
        app.write("k8s/service.yaml", service.replace("west", "east"));
        assertThat(app.check(new KubernetesServiceTargetPortRule())).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.SUSPICION);
        app.write("k8s/service.yaml", service.replace("west", "east").replace("UDP", "TCP"));
        assertThat(app.check(new KubernetesServiceTargetPortRule())).isEmpty();
        app.write("k8s/service.yaml", service.replace("targetPort: http", "targetPort: '8080'"));
        assertThat(app.check(new KubernetesServicePortsRule())).hasSize(1);
    }

    @Test
    public void hpaUsesTheSelectedContainerAndMetricRatherThanEveryPod() {
        String autoscaler = """
                apiVersion: autoscaling/v2
                kind: HorizontalPodAutoscaler
                metadata: {name: shop, namespace: east}
                spec:
                  scaleTargetRef: {apiVersion: apps/v1, kind: Deployment, name: shop}
                  maxReplicas: 5
                  metrics:
                    - type: ContainerResource
                      containerResource:
                        name: cpu
                        container: app
                        target: {type: Utilization, averageUtilization: 140}
                """;
        ProjectFixture app = manifest(DEPLOYMENT).write("k8s/scale.yaml", autoscaler);
        assertThat(app.check(new KubernetesAutoscalerMetricRule())).isEmpty();
        assertThat(app.check(new KubernetesAutoscalerRequestsRule())).isEmpty();
        app.write("k8s/scale.yaml", autoscaler.replace("container: app", "container: log"));
        assertThat(app.check(new KubernetesAutoscalerRequestsRule())).hasSize(1);
        String pods = autoscaler.replace("ContainerResource", "Resource")
                .replace("containerResource:", "resource:").replace("container: app", "");
        app.write("k8s/scale.yaml", pods);
        assertThat(app.check(new KubernetesAutoscalerRequestsRule())).hasSize(1);
        app.write("k8s/scale.yaml", pods.replace("Utilization, averageUtilization: 140", "AverageValue, averageValue: 200m"));
        assertThat(app.check(new KubernetesAutoscalerRequestsRule())).isEmpty();
    }

    @Test
    public void customResourcesAndKustomizePatchesDoNotDeclareIndependentWorkloads() {
        ProjectFixture app = manifest(DEPLOYMENT.replace("apps/v1", "demo.example/v1")
                .replace("matchLabels: {app: shop}", "matchLabels: {app: missing}"))
                .write("k8s/kustomization.yaml", """
                        apiVersion: kustomize.config.k8s.io/v1beta1
                        kind: Kustomization
                        patches:
                          - path: adjust.yaml
                        """)
                .write("k8s/adjust.yaml", """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          selector: {matchLabels: {env: staging}}
                          template:
                            spec:
                              containers:
                                - name: app
                                  volumeMounts: [{name: from-base, mountPath: /data}]
                        """);
        assertThat(app.check(new KubernetesSelectorMismatchRule())).isEmpty();
        assertThat(app.check(new KubernetesVolumeReferenceRule())).isEmpty();
    }

    @Test
    public void jobRetriesAndCronScheduleAreIndependent() {
        ProjectFixture app = manifest("""
                apiVersion: batch/v1
                kind: CronJob
                metadata: {name: reports}
                spec:
                  schedule: "0 0 0 * * *"
                  timeZone: Europe/Moscow
                  concurrencyPolicy: Forbid
                  jobTemplate:
                    spec:
                      completionMode: Indexed
                      parallelism: 3
                      template:
                        spec:
                          restartPolicy: Always
                          containers: [{name: job, image: 'job:1'}]
                """);
        assertThat(app.lines(new KubernetesCronScheduleRule())).containsExactly("shop.yaml:5");
        assertThat(app.check(new KubernetesCronTimeZoneRule())).isEmpty();
        assertThat(app.check(new KubernetesCronConcurrencyRule())).isEmpty();
        assertThat(app.check(new KubernetesJobSettingsRule())).hasSize(1);
        assertThat(app.lines(new KubernetesPodRestartRule())).containsExactly("shop.yaml:14");
    }

    private ProjectFixture manifest(String yaml) {
        return new ProjectFixture(dir).write("k8s/shop.yaml", yaml);
    }
}
