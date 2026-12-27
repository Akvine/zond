package ru.akvine.zond.rules.files;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.XmlParser;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;
import ru.akvine.zond.rules.support.Modules;

/** Режим changeSet, в котором зарегистрирован Java-класс customChange. */
public final class LiquibaseTaskModes {
    private static final String MODE = "runInTransaction";
    private static final String CUSTOM = "customChange";
    private final List<Registration> tasks = new ArrayList<>();
    private final Modules modules;

    public record Registration(String type, Path path, int line, String mode) {
    }

    private LiquibaseTaskModes(ScanContext context) {
        modules = Modules.of(context.sources());
        for (TextFile file : context.textFiles()) {
            if ((file.type() == TextFileType.LIQUIBASE_XML || file.type() == TextFileType.LIQUIBASE_YAML)
                    && !TestPaths.isTest(file.path()) && file.lines().stream().anyMatch(line -> line.contains(CUSTOM))) {
                read(file);
            }
        }
    }

    public static LiquibaseTaskModes of(ScanContext context) {
        return context.indexes().module(LiquibaseTaskModes.class, () -> new LiquibaseTaskModes(context));
    }

    public Optional<Registration> unique(String type, Path source) {
        Registration result = null;
        for (Registration task : tasks) {
            if (!task.type().equals(type) || modules.areSeparate(task.path(), source)) {
                continue;
            }
            if (result != null) {
                return Optional.empty();
            }
            result = task;
        }
        return Optional.ofNullable(result);
    }

    private void read(TextFile file) {
        if (file.type() == TextFileType.LIQUIBASE_XML) {
            XmlParser.parse(file.lines()).ifPresent(root -> {
                for (XmlElement changeSet : root.descendants("changeSet")) {
                    for (XmlElement task : changeSet.children(CUSTOM)) {
                        tasks.add(new Registration(task.attribute("class"), file.path(), task.line(),
                                changeSet.attributes().getOrDefault(MODE, "true")));
                    }
                }
            });
            return;
        }
        for (YamlNode document : YamlParser.parse(file.lines()).orElse(List.of())) {
            for (YamlNode item : document.get("databaseChangeLog").items()) {
                YamlNode changeSet = item.get("changeSet");
                YamlNode mode = changeSet.get(MODE);
                for (YamlNode change : changeSet.get("changes").items()) {
                    YamlNode task = change.get(CUSTOM);
                    if (task.exists()) {
                        tasks.add(new Registration(task.get("class").text(), file.path(), task.line(),
                                mode.exists() ? mode.text() : "true"));
                    }
                }
            }
        }
    }
}
