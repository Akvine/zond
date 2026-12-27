package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.MavenExpressions;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.XmlParser;
import ru.akvine.zond.rules.files.JavaCompilation.Level;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Собирает параметры основной компиляции Maven из свойств, настроек плагина и исполнения compile. */
public final class MavenCompilation {
    private static final Set<String> KEYS = Set.of("source", "target", "release", "compilerArgs");
    private final Map<String, XmlElement> defaults = new HashMap<>();
    private final Map<String, XmlElement> plugin = new HashMap<>();
    private final Map<String, XmlElement> execution = new HashMap<>();
    private final MavenPoms.Model model;

    private MavenCompilation(MavenPoms.Model model) {
        this.model = model;
    }

    public static JavaCompilation read(TextFile file, MavenPoms poms) {
        return poms.model(file).map(model -> new MavenCompilation(model).compile())
                .orElseGet(() -> fragment(file.lines()));
    }

    private JavaCompilation compile() {
        for (XmlElement project : model.lineage().reversed()) {
            boolean inherited = project != model.root();
            collect(project, inherited);
            MavenExpressions.activeDefaults(project).forEach(profile -> collect(profile, inherited));
        }
        return new JavaCompilation(level("release"), level("target"), level("source"),
                JavaCompilation.ABSENT, property("java.version"), compilerArgs());
    }

    private void collect(XmlElement project, boolean inherited) {
        project.child("build").ifPresent(build -> {
            build.child("pluginManagement").ifPresent(managed -> plugins(managed, inherited, defaults));
            plugins(build, inherited, plugin);
        });
    }

    private void plugins(XmlElement section, boolean inherited, Map<String, XmlElement> settings) {
        for (XmlElement entry : section.child("plugins").map(list -> list.children("plugin")).orElse(List.of())) {
            String group = model.resolve(entry.childText("groupId"));
            if (!model.resolve(entry.childText("artifactId")).equals("maven-compiler-plugin")
                    || !group.isEmpty() && !group.equals("org.apache.maven.plugins")
                    || inherited && disabled(entry)) {
                continue;
            }
            merge(entry, settings);
            for (XmlElement run : entry.child("executions").map(list -> list.children("execution")).orElse(List.of())) {
                if (inherited && disabled(run) || run.childText("phase").equals("none")) {
                    continue;
                }
                if (run.childText("id").equals("default-compile")) {
                    merge(run, execution);
                }
            }
        }
    }

    private boolean disabled(XmlElement element) {
        return model.resolve(element.childText("inherited")).equalsIgnoreCase("false");
    }

    private void merge(XmlElement element, Map<String, XmlElement> result) {
        element.child("configuration").ifPresent(config -> {
            if (config.attribute("combine.self").equals("override")) {
                result.clear();
            }
            for (String key : KEYS) {
                config.child(key).ifPresent(value -> result.put(key, value));
            }
        });
    }

    private JavacModules compilerArgs() {
        XmlElement args = setting("compilerArgs");
        if (args == null) {
            return JavacModules.EMPTY;
        }
        List<String> options = args.children().stream().map(XmlElement::text).map(model::resolve).toList();
        return JavacModules.parse(options);
    }

    private XmlElement setting(String key) {
        return execution.getOrDefault(key, plugin.getOrDefault(key, defaults.get(key)));
    }

    private Level level(String key) {
        XmlElement value = setting(key);
        if (value != null) {
            return Level.parse(model.resolve(value.text()), value.line());
        }
        return property("maven.compiler." + key);
    }

    private Level property(String key) {
        String value = model.properties().get(key);
        if (value == null) {
            return JavaCompilation.ABSENT;
        }
        int line = model.root().child("properties").flatMap(props -> props.child(key)).map(XmlElement::line).orElse(1);
        return Level.parse(model.resolve(value), line);
    }

    /** Совместимость с проверкой фрагментов POM. Не ищем теги в комментариях и произвольных вложенных узлах. */
    private static JavaCompilation fragment(List<String> lines) {
        List<String> wrapped = new ArrayList<>(lines.size() + 2);
        wrapped.add("<settings>");
        wrapped.addAll(lines);
        wrapped.add("</settings>");
        XmlElement settings = XmlParser.parse(wrapped).orElse(null);
        if (settings == null) {
            return JavaCompilation.UNKNOWN;
        }
        Level specified = JavaCompilation.ABSENT;
        for (XmlElement element : settings.children()) {
            if (!Set.of("release", "target", "maven.compiler.target", "maven.compiler.release").contains(element.name())) {
                continue;
            }
            Level next = Level.parse(element.text(), Math.max(1, element.line() - 1));
            if (next.value() == 0 || specified.declared() && next.value() != specified.value()) {
                return JavaCompilation.UNKNOWN;
            }
            specified = next;
        }
        Level absent = JavaCompilation.ABSENT;
        return new JavaCompilation(absent, specified, absent, absent, absent);
    }
}
