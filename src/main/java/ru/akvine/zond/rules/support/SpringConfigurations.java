package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Зарегистрированные конфигурации и их @Import в пределах одного приложения и выбранных профилей. */
public final class SpringConfigurations {
    private static final PerSources<SpringConfigurations> INDEX = new PerSources<>();
    private static final Set<String> CONFIGURATIONS = Set.of(
            "SpringBootApplication", "SpringBootConfiguration", "Configuration", "AutoConfiguration");
    private static final Set<String> COMPONENTS = Set.of(
            "Component", "Service", "Controller", "RestController", "Repository");
    private final Modules modules;
    private final List<Registration> definitions;
    private final Map<Optional<Path>, List<Registration>> groups = new HashMap<>();

    public record Registration(SourceFile file, TypeDeclaration<?> type, SpringConditions.Match match) {
        public boolean certain() {
            return match == SpringConditions.Match.YES;
        }

        public boolean configuration() {
            return Annotations.hasAny(type, CONFIGURATIONS);
        }
    }

    private SpringConfigurations(List<SourceFile> sources) {
        modules = Modules.of(sources);
        definitions = collect(sources);
    }

    public static SpringConfigurations of(List<SourceFile> sources) {
        return INDEX.get(sources, SpringConfigurations::new);
    }

    public Optional<Path> application(SourceFile source) {
        return modules.applicationOf(source.path());
    }

    public synchronized List<Registration> forSource(SourceFile source) {
        if (!modules.hasSeveralApplications()) {
            return definitions;
        }
        Optional<Path> application = application(source);
        return groups.computeIfAbsent(application, key -> definitions.stream()
                .filter(item -> modules.sameApplication(key, application(item.file()))).toList());
    }

    public static Optional<AnnotationExpr> annotation(NodeWithAnnotations<?> node, String name, String expectedPackage) {
        return Annotations.findEffective(node, Set.of(name))
                .filter(annotation -> AnnotationOrigin.matches(annotation, expectedPackage))
                .filter(annotation -> ProjectDeclarations.of(annotation).annotation(annotation).isEmpty());
    }

    public static boolean available(TypeDeclaration<?> owner) {
        return !owner.isAnnotationDeclaration() && !Annotations.has(owner, "TestConfiguration")
                && SpringConditions.forNode(owner).match(owner) != SpringConditions.Match.NO;
    }

    public static List<Registration> collect(List<SourceFile> sources) {
        Map<CompilationUnit, SourceFile> files = new IdentityHashMap<>();
        Deque<Registration> pending = new ArrayDeque<>();
        for (SourceFile source : sources) {
            if (ExecutionSources.test(source)) {
                continue;
            }
            files.put(source.unit(), source);
            for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
                if (type.getAnnotations().isEmpty() || type.isAnnotationDeclaration()
                        || !Annotations.hasAny(type, CONFIGURATIONS) && !enablesInfrastructure(type)) {
                    continue;
                }
                enqueue(type, source, SpringConditions.Match.YES, pending);
            }
        }
        Map<TypeDeclaration<?>, Registration> registered = new IdentityHashMap<>();
        List<TypeDeclaration<?>> order = new ArrayList<>();
        while (!pending.isEmpty()) {
            Registration item = pending.removeFirst();
            Registration previous = registered.get(item.type());
            if (previous != null && (previous.certain() || !item.certain())) {
                continue;
            }
            if (previous == null) {
                order.add(item.type());
            }
            registered.put(item.type(), item);
            for (AnnotationExpr annotation : imports(item.type())) {
                for (Expression value : AnnotationValues.expressions(annotation, Set.of("value"))) {
                    if (!value.isClassExpr() || !value.asClassExpr().getType().isClassOrInterfaceType()) {
                        continue;
                    }
                    String name = value.asClassExpr().getType().asClassOrInterfaceType().getNameWithScope();
                    TypeDeclaration<?> imported = ProjectDeclarations.of(value).find(name, value).orElse(null);
                    if (imported == null || imported.isAnnotationDeclaration()) {
                        continue;
                    }
                    SourceFile file = imported.findCompilationUnit().map(files::get).orElse(null);
                    if (file != null) {
                        enqueue(imported, file, item.match(), pending);
                    }
                }
            }
        }
        return order.stream().map(registered::get).toList();
    }

    public static List<AnnotationExpr> imports(TypeDeclaration<?> type) {
        List<AnnotationExpr> result = new ArrayList<>();
        ProjectDeclarations declarations = ProjectDeclarations.of(type);
        for (AnnotationExpr annotation : type.getAnnotations()) {
            if (isImport(annotation)) {
                result.add(annotation);
            }
            declarations.metaAnnotations(annotation).stream().filter(SpringConfigurations::isImport).forEach(result::add);
        }
        return result;
    }

    public static boolean isImport(AnnotationExpr annotation) {
        return annotation.getName().getIdentifier().equals("Import")
                && AnnotationOrigin.matches(annotation, "org.springframework.context.annotation");
    }

    public static boolean enablesInfrastructure(TypeDeclaration<?> type) {
        if (!Annotations.hasAny(type, COMPONENTS)) {
            return false;
        }
        return Annotations.names(type).stream().anyMatch(name -> name.startsWith("Enable") || name.equals("Import"))
                || type.getMethods().stream().anyMatch(method -> Annotations.has(method, "Bean"));
    }

    public static void enqueue(TypeDeclaration<?> type, SourceFile file, SpringConditions.Match parent,
                               Deque<Registration> pending) {
        SpringConditions.Match match = parent;
        for (Node node = type; node instanceof TypeDeclaration<?> owner; node = node.getParentNode().orElse(null)) {
            if (Annotations.has(owner, "TestConfiguration")) {
                return;
            }
            SpringConditions.Match active = SpringConditions.forNode(owner).match(owner);
            if (active == SpringConditions.Match.NO) {
                return;
            }
            if (active == SpringConditions.Match.UNKNOWN) {
                match = active;
            }
        }
        pending.addLast(new Registration(file, type, match));
    }
}
