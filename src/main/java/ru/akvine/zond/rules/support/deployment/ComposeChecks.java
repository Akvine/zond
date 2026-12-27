package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.ComposeFiles;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.Review;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Проверяет факты одного сервиса отдельно от связей, требующих полного проекта Compose. */
public final class ComposeChecks {
    public enum Kind {
        SOURCE, BUILD, PLATFORM, CONTEXT, NETWORK, NETWORK_NAME, VOLUME, OBJECT, SERVICE, CYCLE, CONDITION,
        DISABLED, HEALTH, SCALE, NAME, LIMIT, UNITS, HEAP, INITIAL, DOLLAR, WATCH, HEADROOM, PROFILE
    }

    private static final Set<String> HEALTH = Set.of("CMD", "CMD-SHELL", "NONE");
    private static final Set<String> WATCH = Set.of("sync", "sync+restart", "sync+exec");
    private final FileFindings<Kind> findings = new FileFindings<>(Kind.class);
    private final Map<Path, DockerBuild> builds;

    private ComposeChecks(ScanContext context) {
        builds = DockerBuild.of(context);
        for (ComposeFiles.Model model : ComposeFiles.of(context).models()) {
            ComposeRelations relations = new ComposeRelations(model, findings, builds);
            for (Map.Entry<String, YamlNode> entry : model.services().entrySet()) {
                String name = entry.getKey();
                YamlNode service = entry.getValue();
                if (name.startsWith("x-") || service.get("extends").exists()) {
                    continue;
                }
                checkService(model, name, service);
                relations.service(name, service);
            }
            relations.cycles();
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        ComposeChecks checks = context.indexes().module(ComposeChecks.class, () -> new ComposeChecks(context));
        checks.findings.report(scan, kind);
    }

    private void checkService(ComposeFiles.Model model, String name, YamlNode service) {
        Path file = model.file().path();
        YamlNode build = service.get("build");
        String prefix = "Сервис " + name + ". ";
        if (model.standalone() && !present(build)
                && (!present(service.get("image")) || service.get("image").text().isBlank())) {
            findings.add(Kind.SOURCE, file, service, prefix + "Для самостоятельного запуска файла"
                    + " задайте image или build. При слиянии файлов проверьте итоговый docker compose config.");
        }
        if (present(build.get("dockerfile_inline")) && present(build.get("dockerfile"))) {
            findings.add(Kind.BUILD, file, build.get("dockerfile_inline"),
                    prefix + "dockerfile_inline и dockerfile задают взаимоисключающие источники сборки.");
        }
        YamlNode platform = service.get("platform");
        List<YamlNode> platforms = build.get("platforms").items();
        if (literal(platform) && !platforms.isEmpty() && platforms.stream().allMatch(ComposeChecks::literal)
                && platforms.stream().noneMatch(p -> p.text().equals(platform.text()))) {
            findings.add(Kind.PLATFORM, file, platform, prefix
                    + "Платформа сервиса отсутствует в build.platforms. Добавьте её в список платформ сборки.");
        }
        YamlNode networks = service.get("networks");
        if (literal(service.get("network_mode")) && (!networks.items().isEmpty() || !networks.entries().isEmpty())) {
            findings.add(Kind.NETWORK, file, networks, prefix + "network_mode и networks нельзя задавать вместе.");
        }
        YamlNode test = service.get("healthcheck").get("test");
        if (!test.items().isEmpty()) {
            YamlNode first = test.items().getFirst();
            if (!dynamic(first.text()) && !HEALTH.contains(first.text())) {
                findings.add(Kind.HEALTH, file, first,
                        prefix + "Список healthcheck.test должен начинаться с CMD, CMD-SHELL или NONE.");
            }
        }
        for (YamlNode rule : service.get("develop").get("watch").items()) {
            if (WATCH.contains(rule.get("action").text()) && rule.get("target").text().isBlank()) {
                findings.add(Kind.WATCH, file, rule,
                        prefix + "Задайте путь target в контейнере для синхронизации файлов develop.watch.");
            }
        }
        ComposeResources resources = new ComposeResources(model.file(), findings, prefix);
        resources.inspect(service, ComposeBuild.find(model.file(), service, builds));
    }

    public static boolean present(YamlNode node) {
        return node.exists() && node.scalarType() != YamlNode.ScalarType.NULL;
    }

    public static boolean literal(YamlNode node) {
        return present(node) && !node.text().isBlank() && !dynamic(node.text());
    }

    public static boolean dynamic(String value) {
        return value.contains("$") || value.contains("{{") || value.contains("<<");
    }
}
