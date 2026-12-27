package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.ComposeFiles;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.OrderedCycles;
import ru.akvine.zond.rules.support.deployment.ComposeChecks.Kind;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Отделяет отсутствующую службу от отключённой профилем. required: false допускает второе, но не первое. */
public final class ComposeRelations {
    private static final Set<String> CONDITIONS = Set.of(
            "service_started", "service_healthy", "service_completed_successfully");
    private final ComposeFiles.Model model;
    private final Map<Path, DockerBuild> builds;
    private final FileFindings<Kind> findings;
    private final ComposeReferences references;
    private final Map<String, Set<String>> graph = new LinkedHashMap<>();
    private final Map<String, Map<String, YamlNode>> sites = new HashMap<>();

    public ComposeRelations(ComposeFiles.Model model, FileFindings<Kind> findings, Map<Path, DockerBuild> builds) {
        this.model = model;
        this.findings = findings;
        this.builds = builds;
        references = new ComposeReferences(model, findings);
    }

    public void service(String name, YamlNode service) {
        references.inspect(name, service);
        YamlNode dependencies = service.get("depends_on");
        for (YamlNode reference : dependencies.items()) {
            dependency(name, service, reference.text(), reference, false);
        }
        for (Map.Entry<String, YamlNode> entry : dependencies.entries().entrySet()) {
            dependency(name, service, entry.getKey(), entry.getValue(), true);
        }
        YamlNode network = service.get("network_mode");
        if (network.text().startsWith("service:")) {
            dependency(name, service, network.text().substring("service:".length()), network, false);
        }
    }

    private void dependency(String name, YamlNode service, String target, YamlNode edge, boolean detailed) {
        if (target.isBlank() || ComposeChecks.dynamic(target)) {
            return;
        }
        YamlNode condition = edge.get("condition");
        if (detailed && !ComposeChecks.dynamic(condition.text()) && !CONDITIONS.contains(condition.text())
                && (condition.exists() || model.standalone())) {
            add(Kind.CONDITION, condition.exists() ? condition : edge, "Сервис " + name
                    + " должен задать condition из service_started, service_healthy, service_completed_successfully.");
        }
        YamlNode other = model.services().get(target);
        if (other == null) {
            if (model.standalone()) {
                add(Kind.SERVICE, edge, "Сервис " + name + " ссылается на отсутствующий сервис " + target
                        + ". Проверьте имена в services и подключённые файлы.");
            }
            return;
        }
        graph.computeIfAbsent(name, key -> new LinkedHashSet<>()).add(target);
        sites.computeIfAbsent(name, key -> new HashMap<>()).putIfAbsent(target, edge);
        if (other.get("extends").exists() || !model.standalone() || edge.get("required").is("false")
                || ComposeChecks.dynamic(edge.get("required").text())) {
            return;
        }
        profile(name, service, target, other, edge);
        if ("service_healthy".equals(condition.text()) && disabled(other)) {
            add(Kind.DISABLED, condition, "Сервис " + name + " ожидает service_healthy от " + target
                    + ", где healthcheck отключён. Включите проверку или уточните условие запуска.");
        }
    }

    private void profile(String name, YamlNode service, String target, YamlNode other, YamlNode edge) {
        List<YamlNode> required = other.get("profiles").items();
        List<YamlNode> active = service.get("profiles").items();
        if (required.isEmpty() || !required.stream().allMatch(ComposeChecks::literal)
                || !active.stream().allMatch(ComposeChecks::literal)) {
            return;
        }
        Set<String> possible = new HashSet<>();
        required.forEach(value -> possible.add(value.text()));
        String trigger = active.isEmpty() ? "без профилей" : active.stream().map(YamlNode::text)
                .filter(p -> !possible.contains(p)).findFirst().map(p -> "только с профилем " + p).orElse("");
        if (!trigger.isEmpty()) {
            add(Kind.PROFILE, edge, "При запуске " + trigger + " сервис " + name + " активен, а обязательный "
                    + target + " отключён. Согласуйте профили или активируйте оба явно.");
        }
    }

    private boolean disabled(YamlNode service) {
        YamlNode health = service.get("healthcheck");
        if (health.get("disable").is("true")) {
            return true;
        }
        YamlNode test = health.get("test");
        if (test.exists()) {
            return !test.items().isEmpty() && test.items().getFirst().text().equals("NONE");
        }
        ComposeBuild link = ComposeBuild.find(model.file(), service, builds);
        return link != null && link.image().healthDisabled();
    }

    public void cycles() {
        OrderedCycles cycles = new OrderedCycles(graph);
        Set<String> seen = new HashSet<>();
        for (String root : graph.keySet()) {
            if (seen.contains(root)) {
                continue;
            }
            List<String> cycle = cycles.firstFrom(root);
            if (!cycle.isEmpty()) {
                YamlNode origin = sites.get(root).get(cycle.get(cycle.size() == 1 ? 0 : 1));
                add(Kind.CYCLE, origin, "Цикл запуска сервисов " + String.join(" → ", cycle) + " → " + root
                        + ". Уберите взаимную зависимость или вынесите инициализацию в отдельный сервис.");
                seen.addAll(cycle);
            }
        }
    }

    private void add(Kind kind, YamlNode node, String message) {
        findings.add(kind, model.file().path(), node, message);
    }
}
