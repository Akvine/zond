package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.Review;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Проверки ограничены встроенными типами Kubernetes. Документы CRD с похожими именами не участвуют. */
public final class KubeWorkloads {
    public enum Kind {
        CONTAINER, VOLUME, MOUNT, PATH, SUBPATH, PORT, HOST, REQUEST, LIMIT, RESTART, SELECTOR, EXPRESSION,
        PROGRESS, STRATEGY, ROLLOUT, REPLICAS, BUDGET, HPA, METRIC, UTILIZATION, SERVICE, TARGET, JOB, SCHEDULE,
        ZONE, POLICY
    }

    private static final Set<String> CONTROLLERS = Set.of("Deployment", "DaemonSet", "StatefulSet", "ReplicaSet");
    private static final Set<String> JOBS = Set.of("Job", "CronJob");
    private static final Pattern DNS_NAME = Pattern.compile("[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?");
    private final FileFindings<Kind> findings = new FileFindings<>(Kind.class);

    public record Resource(Path file, YamlNode root, FileFindings<Kind> findings) {
        public void add(Kind kind, YamlNode node, String message) {
            YamlNode at = node.exists() ? node : root;
            String name = root.get("metadata").get("name").text();
            findings.add(kind, file, at, root.get("kind").text() + " " + name + ". " + message);
        }

        public YamlNode spec() {
            return root.get("spec");
        }

        public String namespace() {
            String name = root.get("metadata").get("namespace").text();
            return name.isBlank() ? "default" : name;
        }

        public String kind() {
            return root.get("kind").text();
        }
    }

    private KubeWorkloads(ScanContext context) {
        Kubernetes.Index manifests = Kubernetes.of(context);
        KubeTargets targets = new KubeTargets();
        List<Resource> linked = new ArrayList<>();
        for (TextFile file : context.textFiles()) {
            if (file.type() != TextFileType.KUBERNETES) {
                continue;
            }
            for (Kubernetes.Workload workload : manifests.workloads(file)) {
                Resource resource = new Resource(file.path(), workload.document(), findings);
                new PodLayout(resource, workload).inspect();
                PodBudget.inspect(resource, workload);
                if (CONTROLLERS.contains(workload.kind())) {
                    RolloutChecks.inspect(resource, workload);
                }
                if (JOBS.contains(workload.kind())) {
                    BatchChecks.inspect(resource, workload);
                }
                targets.register(resource, workload);
            }
            for (YamlNode node : manifests.manifests(file)) {
                String api = node.get("apiVersion").text();
                Resource resource = new Resource(file.path(), node, findings);
                if (api.equals("policy/v1") && resource.kind().equals("PodDisruptionBudget")) {
                    RolloutChecks.disruptionBudget(resource);
                } else if (api.equals("v1") && resource.kind().equals("Service")
                        || api.startsWith("autoscaling/") && resource.kind().equals("HorizontalPodAutoscaler")) {
                    linked.add(resource);
                }
            }
        }
        linked.forEach(targets::inspect);
    }

    public static boolean validName(String name) {
        return DNS_NAME.matcher(name).matches();
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        KubeWorkloads checks = context.indexes().module(KubeWorkloads.class, () -> new KubeWorkloads(context));
        checks.findings.report(scan, kind);
    }
}
