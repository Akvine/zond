package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Kind;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Resource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Имена HPA и метки Service разрешаем в пределах пространства имён. Локальный документ имеет приоритет. */
public final class KubeTargets {
    public record Key(String namespace, String kind, String name) {
    }

    public record Label(String namespace, String key, String value) {
    }

    public record Target(Path file, Kubernetes.Workload workload, YamlNode labels) {
        public List<YamlNode> running() {
            List<YamlNode> running = new ArrayList<>(workload.containers());
            workload.podSpec().get("initContainers").items().stream()
                    .filter(c -> c.get("restartPolicy").text().equals("Always")).forEach(running::add);
            return running;
        }
    }

    private final Map<Key, List<Target>> controllers = new HashMap<>();
    private final Map<Label, List<Target>> labels = new HashMap<>();

    public void register(Resource resource, Kubernetes.Workload workload) {
        if (KubeFields.dynamic(resource.root().get("metadata").get("namespace"))) {
            return;
        }
        Key key = new Key(resource.namespace(), workload.kind(), workload.name());
        YamlNode terms = workload.template().get("metadata").get("labels");
        Target target = new Target(resource.file(), workload, terms);
        controllers.computeIfAbsent(key, k -> new ArrayList<>()).add(target);
        terms.entries().forEach((name, value) -> {
            Label label = new Label(resource.namespace(), name, value.text());
            labels.computeIfAbsent(label, k -> new ArrayList<>()).add(target);
        });
    }

    public void inspect(Resource resource) {
        if (resource.kind().equals("Service")) {
            service(resource);
        } else {
            YamlNode ref = resource.spec().get("scaleTargetRef");
            Key key = new Key(resource.namespace(), ref.get("kind").text(), ref.get("name").text());
            List<Target> candidates = local(resource, controllers.getOrDefault(key, List.of()));
            String api = ref.get("apiVersion").text();
            Target selected = candidates.size() == 1 ? candidates.getFirst() : null;
            if (selected != null && !api.isBlank()
                    && !selected.workload().document().get("apiVersion").text().equals(api)) {
                selected = null;
            }
            AutoscalerChecks.inspect(resource, selected);
        }
    }

    private void service(Resource resource) {
        if (resource.spec().get("type").is("ExternalName")) {
            return;
        }
        List<YamlNode> ports = resource.spec().get("ports").items();
        Set<String> names = new HashSet<>();
        List<Target> candidates = null;
        for (YamlNode port : ports) {
            YamlNode name = port.get("name");
            YamlNode target = port.get("targetPort");
            if (KubeFields.dynamic(name) || KubeFields.dynamic(port.get("protocol"))
                    || KubeFields.dynamic(port.get("port")) || KubeFields.dynamic(target)) {
                continue;
            }
            boolean validName = name.text().isEmpty() ? ports.size() == 1
                    : KubeWorkloads.validName(name.text()) && names.add(name.text());
            boolean defaults = !KubeFields.present(target) || target.text().isEmpty()
                    || KubeFields.integer(target).orElse(-1) == 0;
            if (!validName || !KubeFields.portNumber(port.get("port")) || !PodLayout.validProtocol(port)
                    || !defaults && !KubeFields.portNumber(target) && !KubeFields.portName(target)) {
                resource.add(Kind.SERVICE, port, "Проверьте протокол и номера портов Service."
                        + " При нескольких портах им нужны разные имена. Для числового targetPort уберите кавычки.");
                continue;
            }
            if (!KubeFields.portName(target) || resource.spec().get("clusterIP").is("None")) {
                continue;
            }
            if (candidates == null) {
                candidates = matching(resource);
            }
            if (!candidates.isEmpty() && candidates.stream().noneMatch(candidate ->
                    exposes(candidate, target.text(), PodLayout.protocol(port)))) {
                resource.add(Kind.TARGET, target, "В доступных шаблонах подов с подходящими метками"
                        + " не найден targetPort с таким именем и протоколом. Проверьте другие источники подов.");
            }
        }
    }

    private List<Target> matching(Resource resource) {
        Map<String, YamlNode> terms = resource.spec().get("selector").entries();
        List<Target> narrowest = null;
        for (Map.Entry<String, YamlNode> term : terms.entrySet()) {
            if (KubeFields.dynamic(term.getValue())) {
                return List.of();
            }
            Label key = new Label(resource.namespace(), term.getKey(), term.getValue().text());
            List<Target> matching = labels.getOrDefault(key, List.of());
            if (narrowest == null || matching.size() < narrowest.size()) {
                narrowest = matching;
            }
        }
        if (narrowest == null || narrowest.isEmpty()) {
            return List.of();
        }
        return local(resource, narrowest.stream().filter(target -> terms.entrySet().stream().allMatch(item -> {
            YamlNode label = target.labels().get(item.getKey());
            return label.exists() && label.text().equals(item.getValue().text());
        })).toList());
    }

    private List<Target> local(Resource resource, List<Target> candidates) {
        if (candidates.size() < 2) {
            return candidates;
        }
        List<Target> same = candidates.stream().filter(t -> t.file().equals(resource.file())).toList();
        return same.isEmpty() ? candidates : same;
    }

    private boolean exposes(Target target, String name, String protocol) {
        for (YamlNode container : target.running()) {
            for (YamlNode port : container.get("ports").items()) {
                if (KubeFields.dynamic(port.get("name")) || KubeFields.dynamic(port.get("protocol"))
                        || port.get("name").text().equals(name) && PodLayout.protocol(port).equals(protocol)) {
                    return true;
                }
            }
        }
        return false;
    }
}
