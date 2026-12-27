package ru.akvine.zond.rules.files;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.JsonDocument;
import ru.akvine.zond.parsers.JsonHeader;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Общие документы и шаблоны подов в рамках одного сканирования модуля. */
public final class Kubernetes {
    private static final Set<String> TEMPLATE_KINDS = Set.of(
            "Deployment", "StatefulSet", "DaemonSet", "ReplicaSet", "Job", "ReplicationController");
    private static final Set<String> LONG_RUNNING_KINDS = Set.of("Deployment", "StatefulSet", "DaemonSet");

    private Kubernetes() {
    }

    public static Index of(ScanContext context) {
        return context.indexes().module(Index.class, () -> new Index(context));
    }

    public static final class Index {
        private final Map<Path, List<YamlNode>> documents = new ConcurrentHashMap<>();
        private final Map<Path, List<Workload>> workloads = new ConcurrentHashMap<>();
        private final Set<Path> patches = new HashSet<>();

        private Index(ScanContext context) {
            for (TextFile file : context.textFiles()) {
                if (file.type() == TextFileType.KUBERNETES
                        && file.lines().stream().anyMatch(line -> line.contains("Kustomization"))) {
                    documents(file).forEach(doc -> registerPatches(file.path(), doc));
                }
            }
        }

        public List<YamlNode> documents(TextFile file) {
            return documents.computeIfAbsent(file.path(), ignored -> Kubernetes.documents(file));
        }

        public List<YamlNode> manifests(TextFile file) {
            return patches.contains(file.path().toAbsolutePath().normalize()) ? List.of() : documents(file);
        }

        public List<Workload> workloads(TextFile file) {
            return workloads.computeIfAbsent(file.path(), path -> identify(manifests(file)));
        }

        // Неполное описание, которое Kustomize накладывает на базовый ресурс, само по себе не развёртывается.
        private void registerPatches(Path file, YamlNode doc) {
            if (!doc.get("kind").is("Kustomization")) {
                return;
            }
            for (String section : List.of("patches", "patchesStrategicMerge", "patchesJson6902")) {
                for (YamlNode patch : doc.get(section).items()) {
                    String path = patch.isScalar() ? patch.text() : patch.get("path").text();
                    if (!path.isBlank() && !path.contains("\n") && !path.contains(":")) {
                        try {
                            patches.add(file.toAbsolutePath().resolveSibling(path).normalize());
                        } catch (java.nio.file.InvalidPathException invalid) {
                            // Не пытаемся открыть внешние пути или интерпретировать текст патча как файл.
                        }
                    }
                }
            }
        }
    }

    public record Workload(String kind, String name, YamlNode podSpec, YamlNode document) {
        public boolean isLongRunning() {
            return LONG_RUNNING_KINDS.contains(kind);
        }

        public List<YamlNode> containers() {
            return podSpec.get("containers").items();
        }

        public List<YamlNode> allContainers() {
            List<YamlNode> initial = podSpec.get("initContainers").items();
            if (initial.isEmpty()) {
                return containers();
            }
            List<YamlNode> all = new ArrayList<>(initial);
            all.addAll(containers());
            return List.copyOf(all);
        }

        public YamlNode template() {
            YamlNode spec = document.get("spec");
            return switch (kind) {
                case "Pod" -> document;
                case "CronJob" -> spec.get("jobTemplate").get("spec").get("template");
                default -> spec.get("template");
            };
        }
    }

    public static List<YamlNode> documents(TextFile file) {
        List<YamlNode> result = new ArrayList<>();
        List<YamlNode> roots = JsonHeader.matches(file.path())
                ? JsonDocument.parse(file.lines(), new ArrayList<>()).stream().toList()
                : YamlParser.parse(file.lines()).orElse(List.of());
        for (YamlNode root : roots) {
            flatten(root, result);
        }
        return List.copyOf(result);
    }

    public static List<Workload> workloads(TextFile file) {
        return identify(documents(file));
    }

    private static void flatten(YamlNode root, List<YamlNode> result) {
        String kind = root.get("kind").text();
        if (!kind.endsWith("List") || !root.get("items").isList()) {
            result.add(root);
            return;
        }
        String itemKind = kind.substring(0, kind.length() - "List".length());
        for (YamlNode item : root.get("items").items()) {
            if (itemKind.isEmpty() || item.get("kind").exists()) {
                flatten(item, result);
            } else {
                Map<String, YamlNode> values = new LinkedHashMap<>(item.entries());
                values.put("kind", YamlNode.scalar(item.line(), itemKind));
                values.putIfAbsent("apiVersion", root.get("apiVersion"));
                result.add(YamlNode.map(item.line(), values));
            }
        }
    }

    private static List<Workload> identify(List<YamlNode> documents) {
        List<Workload> result = new ArrayList<>();
        for (YamlNode document : documents) {
            String kind = document.get("kind").text();
            YamlNode spec = document.get("spec");
            YamlNode podSpec = switch (kind) {
                case "Pod" -> spec;
                case "CronJob" -> spec.get("jobTemplate").get("spec").get("template").get("spec");
                default -> TEMPLATE_KINDS.contains(kind) ? spec.get("template").get("spec") : YamlNode.missing();
            };
            if (podSpec.isMap() && nativeGroup(document.get("apiVersion").text(), kind)) {
                result.add(new Workload(kind, document.get("metadata").get("name").text(), podSpec, document));
            }
        }
        return List.copyOf(result);
    }

    private static boolean nativeGroup(String apiVersion, String kind) {
        if (apiVersion.isEmpty()) {
            return true;
        }
        return switch (kind) {
            case "ReplicationController", "Pod" -> apiVersion.equals("v1");
            case "CronJob", "Job" -> apiVersion.startsWith("batch/");
            default -> apiVersion.startsWith("apps/") || apiVersion.startsWith("extensions/");
        };
    }
}
