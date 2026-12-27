package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.ComposeFiles;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.deployment.ComposeChecks.Kind;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Имена внешних ресурсов должны быть объявлены даже при external: true. Монтирование пути объявления не требует. */
public final class ComposeReferences {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]*");
    private static final Pattern DRIVE = Pattern.compile("[A-Za-z]:[\\\\/].*");
    private final ComposeFiles.Model model;
    private final FileFindings<Kind> findings;
    private final YamlNode root;

    public ComposeReferences(ComposeFiles.Model model, FileFindings<Kind> findings) {
        this.model = model;
        this.findings = findings;
        root = model.documents().size() == 1 ? model.documents().getFirst() : YamlNode.missing();
    }

    public void inspect(String name, YamlNode service) {
        if (!model.standalone()) {
            return;
        }
        networks(name, service.get("networks"));
        volumes(name, service.get("volumes"));
        for (String section : List.of("configs", "secrets")) {
            for (YamlNode reference : service.get(section).items()) {
                YamlNode source = reference.isScalar() ? reference : reference.get("source");
                if (ComposeChecks.literal(source) && !root.get(section).get(source.text()).exists()) {
                    add(Kind.OBJECT, name, reference, "Ссылка не имеет объявления в разделе " + section
                            + " верхнего уровня. Проверьте source и набор подключённых файлов.");
                }
            }
        }
        YamlNode build = service.get("build");
        YamlNode contexts = build.get("additional_contexts");
        for (YamlNode item : contexts.entries().values()) {
            additional(name, item, item.text());
        }
        for (YamlNode item : contexts.items()) {
            int equals = item.text().indexOf('=');
            if (equals > 0) {
                additional(name, item, item.text().substring(equals + 1));
            }
        }
        for (YamlNode secret : build.get("secrets").items()) {
            YamlNode source = secret.isScalar() ? secret : secret.get("source");
            if (ComposeChecks.literal(source) && !root.get("secrets").get(source.text()).exists()) {
                add(Kind.OBJECT, name, source, "Для build.secrets отсутствует объявление секрета верхнего уровня.");
            }
        }
    }

    private void additional(String name, YamlNode node, String value) {
        if (!value.startsWith("service:") || ComposeChecks.dynamic(value)) {
            return;
        }
        String target = value.substring("service:".length());
        YamlNode source = model.services().get(target);
        if (source == null || !source.get("extends").exists() && !ComposeChecks.present(source.get("build"))) {
            add(Kind.CONTEXT, name, node, "Контекст service: в additional_contexts должен ссылаться"
                    + " на сервис с собственной сборкой build.");
        }
    }

    private void networks(String name, YamlNode reference) {
        Set<String> used = new LinkedHashSet<>(reference.entries().keySet());
        for (YamlNode item : reference.items()) {
            used.add(item.text());
        }
        used.remove("default");
        used.removeIf(value -> !NAME.matcher(value).matches() || root.get("networks").get(value).exists());
        if (!used.isEmpty()) {
            add(Kind.NETWORK_NAME, name, reference, "Не объявлены сети " + String.join(", ", used)
                    + ". Проверьте раздел networks верхнего уровня или подключаемые файлы.");
        }
    }

    private void volumes(String name, YamlNode mounts) {
        for (YamlNode mount : mounts.items()) {
            String source;
            if (mount.isScalar()) {
                String text = mount.text();
                int separator = text.indexOf(':');
                if (separator <= 0 || DRIVE.matcher(text).matches()) {
                    continue;
                }
                source = text.substring(0, separator);
            } else if (mount.get("type").is("volume")) {
                source = mount.get("source").text();
            } else {
                continue;
            }
            if (NAME.matcher(source).matches() && !root.get("volumes").get(source).exists()) {
                add(Kind.VOLUME, name, mount, "Именованный том " + source
                        + " не объявлен в volumes верхнего уровня. Для локального каталога укажите путь.");
            }
        }
    }

    private void add(Kind kind, String name, YamlNode source, String message) {
        findings.add(kind, model.file().path(), source, "Сервис " + name + ". " + message);
    }
}
