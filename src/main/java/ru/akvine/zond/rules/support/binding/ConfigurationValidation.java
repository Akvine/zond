package ru.akvine.zond.rules.support.binding;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.SpringVersions;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringBinding;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.binding.BindingMembers.Member;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Отдельно проверяет включение Bean Validation, каскад вложенных свойств и известные значения. */
public final class ConfigurationValidation {
    private static final Set<String> PREFIX = Set.of("prefix", "value");
    private static final Set<String> VALIDATED = Set.of("Validated");
    private static final Pattern INDEX = Pattern.compile("\\[\\d+]$");
    private static final int MAX_DEPTH = 12;
    private static final int MAX_TYPES = 128;
    private final List<Problem> problems = new ArrayList<>();

    public enum Kind {
        ROOT, CASCADE, VALUE
    }

    public enum Cascade {
        AUTOMATIC, EXPLICIT, UNKNOWN
    }

    public record Problem(Kind kind, Node origin, Path path, int line, String message) {
        public void report(Review scan) {
            if (path == null) {
                scan.report(origin, message);
            } else {
                scan.report(path, line, message);
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ConfigurationValidation index = scan.context().indexes().module(ConfigurationValidation.class,
                () -> new ConfigurationValidation(scan));
        index.problems.stream().filter(problem -> problem.kind() == kind).forEach(problem -> problem.report(scan));
    }

    private ConfigurationValidation(Review scan) {
        List<AnnotationExpr> declarations = new ArrayList<>();
        for (SourceFile source : scan.context().sources()) {
            for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
                if (annotation.getName().getIdentifier().equals("ConfigurationProperties")
                        && AnnotationOrigin.matches(annotation, "org.springframework.boot.context.properties")
                        && !TestClasses.isInside(annotation)) {
                    declarations.add(annotation);
                }
            }
        }
        if (!declarations.isEmpty()) {
            Analyzer analyzer = new Analyzer(scan, problems);
            declarations.forEach(analyzer::inspect);
        }
    }

    public static final class Analyzer {
        private final Review scan;
        private final List<Problem> output;
        private final SpringBinding binding;
        private final BindingMembers members;
        private final Modules modules;
        private final List<SpringVersions.Declared> versions;
        private final Map<String, List<Value>> values = new HashMap<>();
        private final SpringConditions conditions;

        public record Value(Path file, ConfigProperty property, String[] path) {
        }

        private Analyzer(Review scan, List<Problem> output) {
            this.scan = scan;
            this.output = output;
            modules = Modules.of(scan.context().sources());
            binding = new SpringBinding(scan.context().sources());
            members = new BindingMembers(binding);
            versions = SpringVersions.folder(scan.context());
            conditions = SpringConditions.of(scan.context());
            for (ConfigFile file : scan.context().configFiles()) {
                for (ConfigProperty property : file.properties()) {
                    String key = ConfigKeys.normalize(property.key());
                    int dot = key.indexOf('.');
                    if (dot > 0) {
                        values.computeIfAbsent(key.substring(0, dot), ignored -> new ArrayList<>())
                                .add(new Value(file.path(), property, key.split("\\.")));
                    }
                }
            }
        }

        private void inspect(AnnotationExpr source) {
            Node owner = source.getParentNode().orElse(null);
            TypeDeclaration<?> type;
            if (owner instanceof TypeDeclaration<?> declared) {
                type = declared;
            } else if (owner instanceof MethodDeclaration factory) {
                type = binding.declaration(factory.getType()).orElse(null);
            } else {
                return;
            }
            if (type == null || conditions.match(type) == SpringConditions.Match.NO
                    || owner instanceof MethodDeclaration factory && conditions.match(factory) == SpringConditions.Match.NO) {
                return;
            }
            AnnotationExpr enabled = validated(type).orElseGet(() -> owner instanceof MethodDeclaration factory
                    ? validated(factory).orElse(null) : null);
            if (enabled == null) {
                if (constrained(type, Collections.newSetFromMap(new IdentityHashMap<>()), 0)) {
                    output.add(new Problem(Kind.ROOT, source, null, 0, "У " + type.getNameAsString()
                            + " есть ограничения, но не найдено @Validated на типе или фабричном методе."
                            + " Проверьте запуск валидации при привязке настроек"));
                }
                return;
            }
            if (!AnnotationValues.expressions(enabled, Set.of("value")).isEmpty()) {
                return;
            }
            Cascade cascade = mode(source);
            if (cascade == Cascade.EXPLICIT) {
                missingCascade(type, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
            }
            for (String prefix : AnnotationValues.keys(source, PREFIX, scan.classes())) {
                if (!prefix.isBlank() && !prefix.startsWith("<")) {
                    checkValues(source, type, ConfigKeys.normalize(prefix), cascade);
                }
            }
        }

        private Optional<AnnotationExpr> validated(NodeWithAnnotations<?> node) {
            return Annotations.findEffective(node, VALIDATED)
                    .filter(a -> AnnotationOrigin.matches(a, "org.springframework.validation.annotation"));
        }

        private Cascade mode(AnnotationExpr source) {
            Optional<Path> file = Modules.fileOf(source);
            int closest = -1;
            Cascade result = Cascade.UNKNOWN;
            for (SpringVersions.Declared declared : versions) {
                Path base = declared.file().path().toAbsolutePath().normalize().getParent();
                if (file.isPresent() && !file.get().toAbsolutePath().normalize().startsWith(base)) {
                    continue;
                }
                int rank = base.getNameCount();
                Cascade candidate = declared.version().isAtLeast(3, 4, 0) ? Cascade.EXPLICIT : Cascade.AUTOMATIC;
                if (rank == closest && candidate != result) {
                    result = Cascade.UNKNOWN;
                } else if (rank > closest) {
                    closest = rank;
                    result = candidate;
                }
            }
            return result;
        }

        private boolean constrained(TypeDeclaration<?> owner, Set<TypeDeclaration<?>> seen, int depth) {
            if (depth > MAX_DEPTH || seen.size() >= MAX_TYPES || !seen.add(owner)) {
                return false;
            }
            for (Member member : members.of(owner).values()) {
                if (!member.constraints().isEmpty()) {
                    return true;
                }
                TypeDeclaration<?> target = members.target(member.type());
                if (target != null && constrained(target, seen, depth + 1)) {
                    return true;
                }
            }
            return false;
        }

        private void missingCascade(TypeDeclaration<?> owner, Set<TypeDeclaration<?>> seen, int depth) {
            if (depth > MAX_DEPTH || seen.size() >= MAX_TYPES || !seen.add(owner)) {
                return;
            }
            for (Member member : members.of(owner).values()) {
                TypeDeclaration<?> target = members.target(member.type());
                if (target == null || target == owner) {
                    continue;
                }
                if (member.cascade()) {
                    missingCascade(target, seen, depth + 1);
                } else if (constrained(target, Collections.newSetFromMap(new IdentityHashMap<>()), 0)) {
                    output.add(new Problem(Kind.CASCADE, member.type(), null, 0, "В свойстве "
                            + owner.getNameAsString() + "." + member.name() + " вложены ограничения "
                            + target.getNameAsString() + ". Для каскада с Spring Boot 3.4 требуется @Valid"));
                }
            }
        }

        private void checkValues(AnnotationExpr source, TypeDeclaration<?> root, String prefix, Cascade cascade) {
            String[] parts = prefix.split("\\.");
            if (parts.length == 0) {
                return;
            }
            Optional<Path> file = Modules.fileOf(source);
            for (Value value : values.getOrDefault(parts[0], List.of())) {
                String[] path = value.path();
                if (path.length <= parts.length || path.length > parts.length + MAX_DEPTH
                        || !ConfigKeys.normalize(value.property().key()).startsWith(prefix + ".")
                        || file.isPresent() && modules.areSeparate(file.get(), value.file())) {
                    continue;
                }
                Member member = resolve(root, path, parts.length, cascade);
                if (member != null) {
                    BoundConstraint.violation(binding, member, value.property().value()).ifPresent(constraint ->
                            output.add(new Problem(Kind.VALUE, source, value.file(), value.property().line(),
                                    "Свойство '" + value.property().key() + "' нарушает @" + constraint
                                            + " при привязке к " + root.getNameAsString()
                                            + ". Проверьте переопределения и активный профиль")));
                }
            }
        }

        private Member resolve(TypeDeclaration<?> root, String[] path, int start, Cascade cascade) {
            TypeDeclaration<?> owner = root;
            for (int i = start; i < path.length; i++) {
                String name = INDEX.matcher(path[i]).replaceFirst("");
                Member member = members.of(owner).get(name);
                if (member == null) {
                    return null;
                }
                if (i == path.length - 1) {
                    return name.equals(path[i]) && !member.constraints().isEmpty() ? member : null;
                }
                if (cascade != Cascade.AUTOMATIC && !member.cascade()) {
                    return null;
                }
                if (members.map(member.type())) {
                    i++;
                }
                owner = members.target(member.type());
                if (owner == null) {
                    return null;
                }
            }
            return null;
        }
    }
}
