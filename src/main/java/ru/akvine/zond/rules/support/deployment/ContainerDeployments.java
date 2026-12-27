package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.ComposeFiles;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.files.TextFiles;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** План одного сервиса не отменяет замечания в других сервисах, использующих тот же Dockerfile. */
public final class ContainerDeployments {
    public record Site(Path path, int line) {
    }

    private final Map<Site, ContainerPlan> missingExit = new LinkedHashMap<>();
    private final Map<Site, ContainerPlan> unusedOptions = new LinkedHashMap<>();
    private final Set<Site> literal = new java.util.LinkedHashSet<>();
    private final List<ContainerPlan> images = new ArrayList<>();
    private final Map<String, ComposeBuild> byImage = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
    private final Set<JvmCompatibility.Problem> incompatible = new java.util.LinkedHashSet<>();
    private final Set<DockerBuild> selected = new HashSet<>();

    private ContainerDeployments(ScanContext context) {
        Map<Path, DockerBuild> builds = DockerBuild.of(context);
        for (TextFile file : context.textFiles()) {
            if (TextFiles.isCompose(file)) {
                for (YamlNode service : ComposeFiles.services(file, context).values()) {
                    ComposeBuild link = ComposeBuild.find(file, service, builds);
                    linkImage(service.get("image").text(), link);
                    collect(file, service, link, false, false);
                }
            }
        }
        Kubernetes.Index manifests = Kubernetes.of(context);
        for (TextFile file : context.textFiles()) {
            if (TextFiles.isKubernetes(file)) {
                for (Kubernetes.Workload workload : manifests.workloads(file)) {
                    boolean batch = workload.kind().equals("Job") || workload.kind().equals("CronJob")
                            || workload.podSpec().get("restartPolicy").is("Never");
                    for (YamlNode container : workload.containers()) {
                        collect(file, container, byImage.get(container.get("image").text()), true, batch);
                    }
                    for (YamlNode init : workload.podSpec().get("initContainers").items()) {
                        boolean sidecar = init.get("restartPolicy").is("Always");
                        collect(file, init, byImage.get(init.get("image").text()), true, batch || !sidecar);
                    }
                }
            }
        }
        for (DockerBuild build : builds.values()) {
            if (build.target("") != null) {
                ContainerPlan plan = ContainerPlan.image(build);
                images.add(plan);
                if (!selected.contains(build)) {
                    JvmCompatibility.image(build, plan.java()).ifPresent(incompatible::add);
                    check(plan, false);
                }
            }
        }
        if (builds.size() == 1 && images.size() == 1 && images.getFirst().java().application()) {
            checkIndirect(context, builds.values().iterator().next());
        }
    }

    public static ContainerDeployments of(ScanContext context) {
        return context.indexes().module(ContainerDeployments.class, () -> new ContainerDeployments(context));
    }

    public Set<JvmCompatibility.Problem> incompatible() {
        return Set.copyOf(incompatible);
    }

    public List<ContainerPlan> images() {
        return List.copyOf(images);
    }

    public List<ContainerPlan> missingExit() {
        return List.copyOf(missingExit.values());
    }

    public List<ContainerPlan> unusedOptions() {
        return List.copyOf(unusedOptions.values());
    }

    public List<Site> literal() {
        return List.copyOf(literal);
    }

    private void linkImage(String name, ComposeBuild link) {
        if (link == null || name.isBlank() || name.contains("$") || ambiguous.contains(name)) {
            return;
        }
        ComposeBuild prior = byImage.putIfAbsent(name, link);
        if (prior != null && !prior.equals(link)) {
            byImage.remove(name);
            ambiguous.add(name);
        }
    }

    private void collect(TextFile file, YamlNode service, ComposeBuild link, boolean kube, boolean oneShot) {
        if (link != null && link.finalStage()) {
            selected.add(link.build());
        }
        boolean implicit = !kube && link == null && !service.get("entrypoint").exists();
        ContainerPlan plan = ContainerPlan.deployment(file, service, link, kube, implicit);
        JvmCompatibility.deployment(file, service, link, kube, plan.java()).ifPresent(incompatible::add);
        check(oneShot ? plan.forOneShotTask() : plan, false);
    }

    private void check(ContainerPlan plan, boolean onlyOptions) {
        JavaStartup startup = plan.java();
        if (startup.literalLine() > 0 && !onlyOptions) {
            literal.add(new Site(plan.source().path(), startup.literalLine()));
        }
        if (startup.noExit() && !onlyOptions) {
            Site site = new Site(plan.source().path(), startup.command().line());
            missingExit.merge(site, plan, (first, next) -> first.missingExitUncertain() ? next : first);
        }
        if (startup.unusedOptions(plan.forwardedOptions()) && !(plan.inferred() && startup.jvm().unresolved())) {
            Word value = startup.process().environment().get("JAVA_OPTS");
            Site site = new Site(plan.optionsFile().path(), value.line());
            unusedOptions.merge(site, plan, (first, next) -> first.inferred() ? next : first);
        }
    }

    // Внешний тег сам по себе не доказывает родство с образом. При единственном кандидате только просим проверить.
    private void checkIndirect(ScanContext context, DockerBuild candidate) {
        ComposeBuild link = new ComposeBuild(candidate, candidate.target(""), true);
        for (TextFile file : context.textFiles()) {
            if (TextFiles.isCompose(file)) {
                List<YamlNode> services = List.copyOf(ComposeFiles.services(file, context).values());
                if (services.size() == 1) {
                    YamlNode service = services.getFirst();
                    if (!service.get("build").exists() && !service.get("command").exists()
                            && !service.get("entrypoint").exists()
                            && ComposeFiles.environment(service).containsKey("JAVA_OPTS")) {
                        check(ContainerPlan.deployment(file, service, link, false, true), true);
                    }
                }
            } else if (TextFiles.isKubernetes(file)) {
                for (Kubernetes.Workload workload : Kubernetes.of(context).workloads(file)) {
                    List<YamlNode> containers = workload.containers();
                    if (containers.size() != 1) {
                        continue;
                    }
                    YamlNode container = containers.getFirst();
                    if (!container.get("command").exists() && !container.get("args").exists()
                            && !byImage.containsKey(container.get("image").text())
                            && container.get("env").items().stream().anyMatch(e -> e.get("name").is("JAVA_OPTS"))) {
                        check(ContainerPlan.deployment(file, container, link, true, true), true);
                    }
                }
            }
        }
    }
}
