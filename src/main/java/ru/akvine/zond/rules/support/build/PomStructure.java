package ru.akvine.zond.rules.support.build;

import ru.akvine.zond.parsers.MavenExpressions;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.files.MavenPoms;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.build.MavenChecks.Kind;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Разделы Maven имеют собственные пространства идентификаторов. Вложенная configuration принадлежит плагину. */
public final class PomStructure {
    private static final String VERSION = "version";
    private static final String BUILD = "build";
    private static final String PLUGINS = "plugins";
    private static final String PLUGIN_MANAGEMENT = "pluginManagement";
    private static final String PLUGIN_GROUP = "org.apache.maven.plugins";
    private static final Pattern REPO_ID = Pattern.compile("[\\\\/:\"<>|?*]");
    private final Path file;
    private final FileFindings<Kind> findings;
    private final XmlElement root;
    private final Set<String> pinned = new HashSet<>();

    public PomStructure(Path file, FileFindings<Kind> findings, MavenPoms.Model model) {
        this.file = file;
        this.findings = findings;
        root = model.root();
        root.child(BUILD).ifPresent(build -> rememberManaged(build, model.properties()));
    }

    public void check(XmlElement owner, Map<String, String> properties) {
        modules(owner);
        repositories(owner, "repositories", "repository");
        repositories(owner, "pluginRepositories", "pluginRepository");
        for (XmlElement build : owner.children(BUILD)) {
            for (XmlElement block : build.children(PLUGINS)) {
                plugins(block, properties, false, build);
            }
            build.child(PLUGIN_MANAGEMENT).ifPresent(section -> section.children(PLUGINS)
                    .forEach(block -> plugins(block, properties, true, build)));
        }
    }

    private void modules(XmlElement owner) {
        if (owner == root) {
            String packaging = root.child("packaging").map(XmlElement::text).orElse("jar");
            boolean aggregator = root.child("modules").map(m -> !m.children("module").isEmpty()).orElse(false);
            if (packaging.isBlank() || aggregator && !packaging.equals("pom") && !packaging.contains("$")) {
                findings.add(Kind.PACKAGING, file, root.child("packaging").orElse(root), aggregator
                        ? "У проекта с modules укажите packaging со значением pom"
                        : "Пустой packaging. Задайте тип или уберите элемент, чтобы получить jar по умолчанию");
            }
        }
        Set<String> declared = new HashSet<>();
        for (XmlElement block : owner.children("modules")) {
            for (XmlElement module : block.children("module")) {
                if (module.text().isBlank() || !declared.add(module.text())) {
                    findings.add(Kind.MODULE, file, module, "В modules оставьте один непустой путь на модуль");
                }
            }
        }
    }

    private void repositories(XmlElement owner, String list, String element) {
        Set<String> ids = new HashSet<>();
        for (XmlElement block : owner.children(list)) {
            for (XmlElement item : block.children(element)) {
                String id = item.childText("id");
                if (id.isBlank() || !ids.add(id) || id.equals("local")
                        || !id.contains("$") && REPO_ID.matcher(id).find()) {
                    findings.add(Kind.REPOSITORY, file, item.child("id").orElse(item),
                            "Задайте уникальный id репозитория без специальных символов. Имя local зарезервировано");
                }
                if (item.childText("url").isBlank()) {
                    findings.add(Kind.REPOSITORY, file, item,
                            "Отсутствует URL репозитория в разделе " + list);
                }
            }
        }
    }

    private void rememberManaged(XmlElement build, Map<String, String> properties) {
        build.child(PLUGIN_MANAGEMENT).flatMap(section -> section.child(PLUGINS)).ifPresent(block -> {
            for (XmlElement plugin : block.children("plugin")) {
                if (!plugin.childText(VERSION).isBlank()) {
                    pinned.add(coordinates(plugin, properties));
                }
            }
        });
    }

    private void plugins(XmlElement block, Map<String, String> properties, boolean managed, XmlElement build) {
        Set<String> seen = new HashSet<>();
        for (XmlElement plugin : block.children("plugin")) {
            if (plugin.childText("artifactId").isBlank()) {
                findings.add(Kind.COORDINATES, file, plugin, "Укажите artifactId плагина Maven");
                continue;
            }
            String key = coordinates(plugin, properties);
            if (!seen.add(key)) {
                findings.add(Kind.PLUGIN, file, plugin, "Объедините настройки одного плагина в блоке plugins");
            } else if (!managed && plugin.childText(VERSION).isBlank() && root.child("parent").isEmpty()
                    && !pinned.contains(key) && !key.startsWith(PLUGIN_GROUP + ":") && !key.contains("$")
                    && root.child(BUILD).orElse(null) == build && root.child("profiles").isEmpty()) {
                findings.add(Kind.UNPINNED, file, plugin,
                        "Версия плагина не задана ни в build.plugins, ни в build.pluginManagement");
            }
            executions(plugin);
        }
    }

    private String coordinates(XmlElement plugin, Map<String, String> properties) {
        String group = plugin.child("groupId").map(XmlElement::text).orElse(PLUGIN_GROUP);
        return MavenExpressions.resolve(group + ":" + plugin.childText("artifactId"), properties);
    }

    private void executions(XmlElement plugin) {
        Set<String> ids = new HashSet<>();
        for (XmlElement block : plugin.children("executions")) {
            for (XmlElement execution : block.children("execution")) {
                String id = execution.child("id").map(XmlElement::text).orElse("default");
                if (!ids.add(id)) {
                    findings.add(Kind.EXECUTION, file, execution, "Для каждого execution в плагине нужен уникальный id."
                            + " При отсутствии id Maven использует имя default");
                }
            }
        }
    }
}
