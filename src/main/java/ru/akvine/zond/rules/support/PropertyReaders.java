package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.SpringPropertyMetadata;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.binding.IndirectPropertyKeys;
import ru.akvine.zond.rules.support.binding.MicroProfileBindings;
import ru.akvine.zond.rules.support.binding.PropertyDefinitions;
import ru.akvine.zond.rules.support.binding.PropertyReadNames;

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
    private final IndirectPropertyKeys indirect;

    public static final class Reads {
        private final PropertyReadNames names = new PropertyReadNames();
        private final Set<String> used = new HashSet<>();
        private final Set<String> mapPrefixes = new HashSet<>();

        public boolean contains(String key, String raw) {
            if (names.contains(raw)) {
                return true;
            }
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
        indirect = new IndirectPropertyKeys(PropertyDefinitions.of(context), classes, candidates);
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
                literal(literal, reads);
            }
            for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
                if (CONDITIONS.contains(annotation.getName().getIdentifier())
                        && AnnotationOrigin.matches(annotation, "org.springframework.boot.autoconfigure.condition")) {
                    condition(annotation, reads);
                }
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (ACCESS.contains(call.getNameAsString()) && !call.getArguments().isEmpty()) {
                    access(call, source.path(), reads);
                }
            }
        }
        for (ConfigFile file : context.configFiles()) {
            Reads reads = scope(file.path());
            file.properties().forEach(property -> placeholders(property.value(), reads));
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

    public void literal(StringLiterals.LiteralText literal, Reads reads) {
        String text = literal.text();
        if (text.contains("${")) {
            placeholders(text, reads);
            return;
        }
        Node parent = literal.node().getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call && ACCESS.contains(call.getNameAsString())
                && DynamicPropertyKeys.source(call)) {
            // Отдельно проверяем только ключ. Второй аргумент getProperty может быть запасным значением.
            return;
        }
        if (parent instanceof AnnotationExpr || parent instanceof MemberValuePair || parent instanceof ArrayInitializerExpr) {
            AnnotationExpr annotation = literal.node().findAncestor(AnnotationExpr.class).orElse(null);
            if (annotation != null && (CONDITIONS.contains(annotation.getName().getIdentifier())
                    || ValuePlaceholders.isValue(annotation) && !text.contains("#{"))) {
                return;
            }
        }
        record(text, reads);
    }

    public void placeholders(String text, Reads reads) {
        if (text != null && text.contains("${")) {
            ValuePlaceholders.references(text, key -> reads.names.add(key, true));
        }
    }

    public void access(MethodCallExpr call, Path reader, Reads reads) {
        if (DynamicPropertyKeys.source(call)) {
            Expression key = LocalTypes.initialExpression(call.getArgument(0));
            boolean spring = DynamicPropertyKeys.springEnvironment(call);
            if (indirect.record(key, reader, spring, reads.names)) {
                return;
            }
            Optional<String> value = AnnotationValues.text(key, classes);
            if (value.isPresent()) {
                reads.names.add(value.get(), spring);
                return;
            }
        }
        DynamicPropertyKeys.read(call, classes)
                .ifPresent(pattern -> pattern.matchCandidates(candidates, reads.used::add));
    }

    private Reads scope(Path file) {
        return modules.applicationOf(file)
                .map(module -> applications.computeIfAbsent(module, ignored -> new Reads())).orElse(common);
    }

    public boolean reads(String key, Path file) {
        if (key.startsWith("%") && key.contains(".")) {
            key = key.substring(key.indexOf('.') + 1);
        }
        String raw = key;
        String actualKey = ConfigKeys.normalize(key);
        if (common.contains(actualKey, raw)) {
            return true;
        }
        Optional<Path> application = modules.applicationOf(file);
        if (application.isPresent()) {
            Path module = application.get();
            if (readsIn(module, actualKey, raw)) {
                return true;
            }
            for (Path dependency : modules.relatedModules(module)) {
                if (readsIn(dependency, actualKey, raw)) {
                    return true;
                }
            }
        } else if (applications.values().stream().anyMatch(reads -> reads.contains(actualKey, raw))) {
            return true;
        }
        Set<SpringPropertyMetadata> metadata = libraries.get(modules.moduleOf(file));
        return metadata != null && metadata.stream().anyMatch(library -> library.recognizes(actualKey));
    }

    public boolean readsIn(Path module, String key, String raw) {
        Reads reads = applications.get(module);
        return reads != null && reads.contains(key, raw);
    }

    private void condition(AnnotationExpr annotation, Reads reads) {
        String prefix = AnnotationValues.keys(annotation, Set.of("prefix"), classes).stream().findFirst().orElse("");
        if (!prefix.isBlank() && !prefix.endsWith(".")) {
            prefix += ".";
        }
        for (String name : AnnotationValues.keys(annotation, Set.of("name", "value"), classes)) {
            reads.names.add(prefix + name, true);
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
