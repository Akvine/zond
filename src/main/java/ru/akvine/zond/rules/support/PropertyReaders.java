package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.SpringPropertyMetadata;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.binding.MicroProfileBindings;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Индексирует упоминания целых ключей. Не хранит копии всех строк проекта и значений настроек. */
public final class PropertyReaders {
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\d\\[\\]]+(?:\\.[\\p{L}\\d\\[\\]]++)*+");
    private static final Set<String> CONDITIONS = Set.of("ConditionalOnProperty", "ConditionalOnBooleanProperty");
    private static final Set<String> ACCESS = Set.of("getProperty", "getRequiredProperty", "containsProperty");
    private final NavigableSet<String> candidates = new TreeSet<>();
    private final Map<Path, Reads> applications = new HashMap<>();
    private final Reads common = new Reads();
    private final Map<Optional<Path>, Set<SpringPropertyMetadata>> libraries = new HashMap<>();
    private final Modules modules;
    private final ProjectClasses classes;

    public static final class Reads {
        private final Set<String> used = new HashSet<>();
        private final Set<String> mapPrefixes = new HashSet<>();

        public boolean contains(String key) {
            int index = key.indexOf('[');
            if (used.contains(key) || index > 0 && mapPrefixes.contains(key.substring(0, index))) {
                return true;
            }
            if (!mapPrefixes.isEmpty()) {
                for (int dot = key.lastIndexOf('.'); dot > 0; dot = key.lastIndexOf('.', dot - 1)) {
                    if (mapPrefixes.contains(key.substring(0, dot))) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    public PropertyReaders(ScanContext context) {
        modules = Modules.of(context.sources());
        classes = ProjectClasses.of(context.sources());
        for (ConfigFile file : context.configFiles()) {
            file.properties().forEach(property -> candidates.add(ConfigKeys.normalize(property.key())));
        }
        for (MicroProfileBindings.Usage usage : MicroProfileBindings.of(context).usages()) {
            String name = ConfigKeys.normalize(usage.key());
            Reads reads = Modules.fileOf(usage.source()).map(this::scope).orElse(common);
            reads.used.add(name);
            if (usage.prefix()) {
                reads.mapPrefixes.add(name);
            }
        }
        for (SourceFile source : context.sources()) {
            Reads reads = scope(source.path());
            if (source.unit().containsData(SpringPropertyMetadata.KEY)) {
                libraries.computeIfAbsent(modules.moduleOf(source.path()), key -> new HashSet<>())
                        .add(source.unit().getData(SpringPropertyMetadata.KEY));
            }
            for (StringLiterals.LiteralText literal : StringLiterals.findComplete(source)) {
                record(literal.text(), reads);
            }
            for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
                if (CONDITIONS.contains(annotation.getName().getIdentifier())) {
                    condition(annotation, reads);
                }
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (call.getNameAsString().equals("bind") && call.getArguments().size() == 2) {
                    mapBinding(call, reads);
                }
                if (ACCESS.contains(call.getNameAsString()) && !call.getArguments().isEmpty()) {
                    DynamicPropertyKeys.read(call, classes)
                            .ifPresent(pattern -> pattern.matchCandidates(candidates, reads.used::add));
                }
            }
        }
        for (ConfigFile file : context.configFiles()) {
            Reads reads = scope(file.path());
            file.properties().forEach(property -> record(property.value(), reads));
        }
        for (TextFile file : context.textFiles()) {
            Reads reads = scope(file.path());
            for (String line : file.lines()) {
                if (line.contains("$") || line.contains("source=") || line.contains("source =")
                        || line.contains("property") || line.contains("Property")) {
                    record(line, reads);
                }
            }
        }
    }

    private Reads scope(Path file) {
        return modules.applicationOf(file)
                .map(module -> applications.computeIfAbsent(module, ignored -> new Reads())).orElse(common);
    }

    public boolean reads(String key, Path file) {
        if (key.startsWith("%") && key.contains(".")) {
            key = key.substring(key.indexOf('.') + 1);
        }
        String actualKey = key;
        if (common.contains(actualKey)) {
            return true;
        }
        Optional<Path> application = modules.applicationOf(file);
        if (application.isPresent()) {
            Path module = application.get();
            if (readsIn(module, actualKey)) {
                return true;
            }
            for (Path dependency : modules.relatedModules(module)) {
                if (readsIn(dependency, actualKey)) {
                    return true;
                }
            }
        } else if (applications.values().stream().anyMatch(reads -> reads.contains(actualKey))) {
            return true;
        }
        Set<SpringPropertyMetadata> metadata = libraries.get(modules.moduleOf(file));
        return metadata != null && metadata.stream().anyMatch(library -> library.recognizes(actualKey));
    }

    private boolean readsIn(Path module, String key) {
        Reads reads = applications.get(module);
        return reads != null && reads.contains(key);
    }

    private void mapBinding(MethodCallExpr call, Reads reads) {
        Expression scope = call.getScope().orElse(null);
        if (!(Nodes.unwrap(call.getArgument(1)) instanceof MethodCallExpr bindable)
                || !bindable.getNameAsString().equals("mapOf")
                || !MethodCalls.isStaticCallOn(bindable, "org.springframework.boot.context.properties.bind.Bindable")) {
            return;
        }
        boolean factory = scope instanceof MethodCallExpr get && get.getNameAsString().equals("get")
                && MethodCalls.isStaticCallOn(get, "org.springframework.boot.context.properties.bind.Binder");
        if (factory || scope != null && LibraryTypes.isType(scope, "org.springframework.boot.context.properties.bind.Binder")) {
            AnnotationValues.text(call.getArgument(0), classes).filter(name -> !name.isBlank())
                    .map(ConfigKeys::normalize).ifPresent(reads.mapPrefixes::add);
        }
    }

    private void condition(AnnotationExpr annotation, Reads reads) {
        String prefix = AnnotationValues.keys(annotation, Set.of("prefix"), classes).stream().findFirst().orElse("");
        if (!prefix.isBlank() && !prefix.endsWith(".")) {
            prefix += ".";
        }
        for (String name : AnnotationValues.keys(annotation, Set.of("name", "value"), classes)) {
            record(prefix + name, reads);
        }
    }

    private void record(String text, Reads reads) {
        String normalized = ConfigKeys.normalize(text);
        if (candidates.contains(normalized)) {
            reads.used.add(normalized);
            return;
        }
        if (!normalized.contains(".") && !normalized.contains("$")) {
            return;
        }
        Matcher words = NAME.matcher(normalized);
        while (words.find()) {
            String word = words.group();
            if (candidates.contains(word)) {
                reads.used.add(word);
            }
        }
    }
}
