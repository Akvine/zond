package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.resources.InvalidKubernetesQuantityRule;
import ru.akvine.zond.rules.resources.JvmHeapExceedsContainerMemoryRule;
import ru.akvine.zond.rules.resources.JvmInitialHeapAboveMaximumRule;
import ru.akvine.zond.rules.resources.KubernetesCpuPrecisionRule;
import ru.akvine.zond.rules.resources.KubernetesMemoryInMillibytesRule;
import ru.akvine.zond.rules.resources.KubernetesNoResourceLimitsRule;
import ru.akvine.zond.rules.resources.KubernetesRequestAboveLimitRule;
import ru.akvine.zond.rules.resources.MaskedRamPercentageRule;
import ru.akvine.zond.rules.resources.MissingJavaMemoryLimitRule;
import ru.akvine.zond.rules.support.deployment.KubeQuantity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class KubeResourcesPrecisionTest {
    private static final String POD = """
            @@pod.yaml
            apiVersion: v1
            kind: Pod
            spec:
              containers:
                - name: app
            """;

    @ParameterizedTest
    @CsvSource({"1.5Gi,1610612736", "64Mi,67108864", "64M,64000000", "6.4e7,64000000",
            "400m,0.4", "0.5,0.5", "1.25k,1250", "1E,1000000000000000000", "1e-3,0.001",
            "1u,0.000001", "100n,0.0000001", "0.000000000001,0.000000001", "1Ki,1024", "Mi,0"})
    public void translatesKubectlQuantitiesExactly(String value, String expected) {
        assertThat(KubeQuantity.parse(value).orElseThrow()).isEqualByComparingTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"10MB", "1K", "1MiB", "1.0.1", "1mi", "-3Gi", "100mCPU", "1GB", "1ki"})
    public void rejectsWrongSuffixAndNegativeResources(String raw) {
        ScanContext context = pod("resources: {limits: {memory: '" + raw + "'}}");
        assertThat(new InvalidKubernetesQuantityRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(6);
    }

    @Test
    public void handlesLargeExponentsWithoutAllocatingTheExpandedDecimal() {
        assertThat(KubeQuantity.parse("1e2147483647")).isEmpty();
        assertThat(KubeQuantity.parse("1e-2147483648")).isEmpty();
        assertThat(KubeQuantity.parse("9".repeat(100_000))).isEmpty();
        ScanContext unresolved = pod("resources: {limits: {memory: '${MEM_LIMIT}'}}");
        assertThat(new InvalidKubernetesQuantityRule().checkContext(unresolved)).isEmpty();
        assertThat(new JvmHeapExceedsContainerMemoryRule().checkContext(unresolved)).isEmpty();
    }

    @Test
    public void oneDeclarationCanDefineBothTheLimitAndDefaultRequest() {
        KubernetesNoResourceLimitsRule rule = new KubernetesNoResourceLimitsRule();
        assertThat(rule.checkContext(pod("resources: {limits: {memory: 1Gi}}"))).isEmpty();
        assertThat(rule.checkContext(pod("resources: {requests: {memory: 1Gi}}"))).hasSize(1);
        assertThat(rule.checkContext(pod("resources: {limits: {memory: null}}"))).hasSize(1);
        assertThat(rule.checkContext(pod("resources: {limits: {cpu: 1}}"))).isEmpty();
        assertThat(rule.checkContext(pod("resources: {limits: {example.org/custom: 1}}"))).hasSize(1);
    }

    @Test
    public void independentCpuAndMemoryUseTheCorrectDecimalScale() {
        ScanContext context = pod("""
                resources:
                  limits: {cpu: 1, memory: 1G, ephemeral-storage: 2Gi}
                  requests: {cpu: 1000m, memory: 1024Mi, ephemeral-storage: 2000M}
                """);
        assertThat(new KubernetesRequestAboveLimitRule().checkContext(context))
                .singleElement().satisfies(v -> assertThat(v.message()).contains("1024Mi", "1G"));
        assertThat(new KubernetesCpuPrecisionRule().checkContext(context)).isEmpty();
        assertThat(new KubernetesMemoryInMillibytesRule().checkContext(context)).isEmpty();
        ScanContext small = pod("resources: {limits: {cpu: 1.5m, memory: 1024m}}");
        assertThat(new KubernetesCpuPrecisionRule().checkContext(small)).hasSize(1);
        assertThat(new KubernetesMemoryInMillibytesRule().checkContext(small)).hasSize(1);
        assertThat(new InvalidKubernetesQuantityRule().checkContext(small)).isEmpty();
    }

    @Test
    public void explicitArgsAndEnvironmentFollowTheHotSpotPrecedence() {
        String env = """
                resources: {limits: {memory: 64Mi}}
                env:
                  - {name: JAVA_TOOL_OPTIONS, value: -Xmx96m}
                  - {name: JDK_JAVA_OPTIONS, value: -Xmx48m}
                """;
        JvmHeapExceedsContainerMemoryRule rule = new JvmHeapExceedsContainerMemoryRule();
        assertThat(rule.checkContext(pod(env))).isEmpty();
        assertThat(rule.checkContext(pod(env + "command: [java, -Xmx64m, -jar, app.jar]"))).hasSize(1);
        assertThat(rule.checkContext(pod(env + """
                  - {name: _JAVA_OPTIONS, value: -XX:MaxHeapSize=64m}
                command: [java, -Xmx32m, -jar, app.jar]
                """))).hasSize(1);
        assertThat(rule.checkContext(pod(env + "args: [-Xmx96m, -Xmx32m]"))).isEmpty();
        assertThat(rule.checkContext(pod(env + "args: [-Xmx32m, -Xmx96m]"))).hasSize(1);
        assertThat(rule.checkContext(pod(env + "args: [-Xmx9999999999999999999g]"))).isEmpty();
    }

    @Test
    public void javaOptsRequiresExpansionAndMainArgumentsAreNotVmOptions() {
        JvmHeapExceedsContainerMemoryRule rule = new JvmHeapExceedsContainerMemoryRule();
        String container = """
                resources: {limits: {memory: 64M}}
                env: [{name: JAVA_OPTS, value: -Xmx64m}]
                """;
        for (String command : List.of("[java, -jar, app.jar, -Xmx1g]", "[java, -cp, lib, demo.Main, -Xmx1g]",
                "[echo, -Xmx1g]", "[java, -jar, app.jar]", "[sh, -c, 'echo java -Xmx1g']")) {
            assertThat(rule.checkContext(pod(container + "command: " + command))).as(command).isEmpty();
        }
        for (String command : List.of("[java, '$(JAVA_OPTS)', -jar, app.jar]",
                "[sh, -c, 'exec java $JAVA_OPTS -jar app.jar']", "[java, -Xmx67108864, Main]")) {
            assertThat(rule.checkContext(pod(container + "command: " + command))).as(command).hasSize(1);
        }
    }

    @Test
    public void onlyExplicitEffectiveOptionsConflict() {
        JvmInitialHeapAboveMaximumRule rule = new JvmInitialHeapAboveMaximumRule();
        assertThat(rule.checkContext(pod("args: [-Xms2g, -Xmx1g]"))).hasSize(1);
        assertThat(rule.checkContext(pod("args: [-Xms2g, -Xmx1g, -Xms64m]"))).isEmpty();
        assertThat(rule.checkContext(pod("args: [-Xms2g, -Xmx1g, -Xmx2g]"))).isEmpty();
        assertThat(rule.checkContext(pod("args: [-XX:InitialHeapSize=2g, -XX:MaxHeapSize=1g]"))).hasSize(1);
        MaskedRamPercentageRule percentage = new MaskedRamPercentageRule();
        assertThat(percentage.checkContext(pod("args: [-Xmx64m, -XX:MaxRAMPercentage=50]"))).hasSize(1);
        assertThat(percentage.checkContext(pod("args: [-Xmx64m, -XX:InitialRAMPercentage=5]"))).isEmpty();
        assertThat(percentage.checkContext(pod("""
                env: [{name: JDK_JAVA_OPTIONS, value: -XX:MaxRAMPercentage=50}]
                command: [java, -Xmx64m, -jar, service.jar]
                """))).isEmpty();
    }

    @Test
    public void limitsApplyWithinOneContainerAndItsPod() {
        ScanContext context = sample("""
                @@pod.yml
                apiVersion: v1
                kind: Pod
                spec:
                  resources: {limits: {memory: 1Gi}}
                  initContainers:
                    - name: migrate
                      command: [java, -Xmx1g, Main]
                      resources: {limits: {memory: 2Gi}}
                  containers:
                    - name: app
                      command: [java, -Xmx512m, Main]
                      resources: {limits: {cpu: 1}}
                    - name: logs
                      resources: {limits: {memory: 32Mi}}
                """);
        assertThat(new MissingJavaMemoryLimitRule().checkContext(context)).isEmpty();
        assertThat(new JvmHeapExceedsContainerMemoryRule().checkContext(context)).singleElement()
                .satisfies(v -> assertThat(v.message()).contains("migrate", "1Gi"));
        assertThat(new MissingJavaMemoryLimitRule().checkContext(
                pod("resources: {limits: {cpu: 1}}\ncommand: [java, -Xmx512m, Main]"))).hasSize(1);
    }

    @Test
    public void loadsJsonOnlyWithRootTypeAndHandlesTypedLists(@TempDir Path temp) throws IOException {
        FileSystemTextFileLoader loader = new FileSystemTextFileLoader();
        Path file = temp.resolve("objects.json");
        String document = """
                {
                  "items": [
                    {"spec": {"containers": [{"name": "app", "args": ["-Xmx64m"],
                      "resources": {"limits": {"memory": "64Mi"}}}]}}
                  ],
                  "kind": "PodList", "apiVersion": "v1"
                }
                """;
        Files.writeString(file, document);
        TextFile typed = loader.read(file).orElseThrow();
        assertThat(typed.type()).isEqualTo(TextFileType.KUBERNETES);
        assertThat(Kubernetes.workloads(typed)).extracting(Kubernetes.Workload::kind).containsExactly("Pod");
        ScanContext context = sample("@@objects.json\n" + document);
        assertThat(new JvmHeapExceedsContainerMemoryRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(4);
        Files.writeString(file, "{\"example\":" + document + "}");
        assertThat(loader.read(file)).isEmpty();
        assertThat(TextFileType.of(Path.of("x.yaml"), List.of("  {apiVersion: v1, kind: Pod}")))
                .contains(TextFileType.KUBERNETES);
        assertThat(TextFileType.of(Path.of("x.yaml"), List.of("example:", "  apiVersion: v1", "  kind: Pod")))
                .isEmpty();
    }

    @Test
    public void skipsKustomizePatchesAndKeepsTheIndexLocal() {
        String base = POD + "      args: [-Xmx64m]\n";
        ScanContext context = sample(base + """
                @@kustomization.yaml
                kind: Kustomization
                apiVersion: kustomize.config.k8s.io/v1beta1
                patches:
                  - path: pod.yaml
                """);
        TextFile file = context.textFiles().getFirst();
        assertThat(Kubernetes.of(context).workloads(file)).isEmpty();
        ScanContext other = sample(base);
        assertThat(Kubernetes.of(other)).isNotSameAs(Kubernetes.of(context));
        assertThat(Kubernetes.of(other).documents(file)).isSameAs(Kubernetes.of(other).documents(file));
        assertThat(Kubernetes.of(other).workloads(file)).hasSize(1);
        assertThat(Kubernetes.of(other).workloads(file)).isSameAs(Kubernetes.of(other).workloads(file));
    }

    private ScanContext pod(String body) {
        return sample(POD + body.indent(6));
    }
}
