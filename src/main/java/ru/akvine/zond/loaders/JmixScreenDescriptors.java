package ru.akvine.zond.loaders;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.XmlParser;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Связывает экран с уже прочитанным ресурсом того же модуля и набора исходников. */
public final class JmixScreenDescriptors {
    private static final DataKey<JmixScreenDescriptors> KEY = new DataKey<>() {};
    private static final int MAX_ELEMENTS = 10_000;

    private final Map<String, XmlElement> components;

    private final Map<String, String> containers;

    private final Set<String> buttonActions;

    private JmixScreenDescriptors(Map<String, XmlElement> components, Map<String, String> containers,
                                  Set<String> buttonActions) {
        this.buttonActions = Set.copyOf(buttonActions);
        this.components = Map.copyOf(components);
        this.containers = Map.copyOf(containers);
    }

    /** Идентификатор источника данных поля с учётом родительской формы. */
    public String dataContainer(String id) {
        return containers.getOrDefault(id, "");
    }

    public static void install(ScanContext context) {
        Map<Path, TextFile> resources = new HashMap<>();
        for (TextFile file : context.textFiles()) {
            if (file.type() == TextFileType.JMIX_SCREEN) {
                resources.put(file.path().toAbsolutePath().normalize(), file);
            }
        }
        for (SourceFile source : context.sources()) {
            for (TypeDeclaration<?> controller : source.unit().getTypes()) {
                if (controller.containsData(KEY)) {
                    controller.removeData(KEY);
                }
                if (!resources.isEmpty() && Annotations.has(controller, "UiController")) {
                    Annotations.find(controller, "UiDescriptor")
                            .flatMap(JmixScreenDescriptors::descriptor)
                            .flatMap(resource -> resolve(source, resource))
                            .map(resources::get)
                            .flatMap(JmixScreenDescriptors::index)
                            .ifPresent(screen -> controller.setData(KEY, screen));
                }
            }
        }
    }

    public static Optional<JmixScreenDescriptors> of(Node node) {
        return node.findAncestor(TypeDeclaration.class)
                .filter(controller -> controller.containsData(KEY))
                .map(controller -> controller.getData(KEY));
    }

    /** Проверку доступности действия нельзя переносить через кнопку с собственной настройкой enabled. */
    public boolean guardedByAction(String id) {
        return buttonActions.contains(id);
    }

    public Optional<XmlElement> component(String id, String tag) {
        return Optional.ofNullable(components.get(id)).filter(element -> element.name().equals(tag));
    }

    private static Optional<String> descriptor(AnnotationExpr annotation) {
        if (annotation.isSingleMemberAnnotationExpr()) {
            return literal(annotation.asSingleMemberAnnotationExpr().getMemberValue());
        }
        if (!annotation.isNormalAnnotationExpr()) {
            return Optional.empty();
        }
        return annotation.asNormalAnnotationExpr().getPairs().stream()
                .filter(pair -> Set.of("value", "path").contains(pair.getNameAsString()))
                .findFirst().flatMap(pair -> literal(pair.getValue()));
    }

    private static Optional<String> literal(Expression expression) {
        return ConstantValues.evaluate(expression).filter(String.class::isInstance).map(String.class::cast);
    }

    private static Optional<Path> resolve(SourceFile file, String resource) {
        if (!resource.endsWith(".xml") || resource.contains("..")
                || !resource.matches("[\\p{L}\\p{N}_./-]+")) {
            return Optional.empty();
        }
        Path directory = file.path().toAbsolutePath().normalize().getParent();
        Path java = directory;
        while (java != null && !java.endsWith("java")) {
            java = java.getParent();
        }
        if (java == null || java.getParent() == null) {
            return Optional.empty();
        }
        Path root = java.resolveSibling("resources");
        Path result = resource.startsWith("/") ? root.resolve(resource.substring(1))
                : root.resolve(java.relativize(directory)).resolve(resource);
        return result.normalize().startsWith(root) ? Optional.of(result.normalize()) : Optional.empty();
    }

    private static Optional<JmixScreenDescriptors> index(TextFile file) {
        XmlElement root = XmlParser.parse(file.lines()).filter(element -> element.name().equals("window"))
                .filter(element -> element.attribute("extends").isBlank()).orElse(null);
        if (root == null) {
            return Optional.empty();
        }
        Map<String, XmlElement> found = new HashMap<>();
        Set<String> repeated = new HashSet<>();
        Set<String> actions = new HashSet<>();
        Set<String> overrides = new HashSet<>();
        Map<String, String> containers = new HashMap<>();
        Deque<XmlElement> pending = new ArrayDeque<>(root.children());
        int count = 0;
        while (!pending.isEmpty()) {
            if (++count > MAX_ELEMENTS) {
                return Optional.empty();
            }
            XmlElement component = pending.removeFirst();
            String action = component.attribute("action");
            if (!action.isBlank()) {
                if (component.name().equals("button") && component.attribute("enabled").isBlank()) {
                    actions.add(action);
                } else {
                    overrides.add(action);
                }
            }
            String id = component.attribute("id");
            if (!id.isEmpty() && found.putIfAbsent(id, component) != null) {
                repeated.add(id);
            }
            if (component.name().equals("form") && !component.attribute("dataContainer").isBlank()) {
                for (XmlElement child : component.children()) {
                    if (child.name().equals("column")) {
                        child.children().forEach(control -> bind(containers, component, control));
                    } else {
                        bind(containers, component, child);
                    }
                }
            }
            if (!id.isEmpty() && !component.attribute("dataContainer").isBlank()) {
                containers.put(id, component.attribute("dataContainer"));
            }
            pending.addAll(component.children());
        }
        repeated.forEach(found::remove);
        repeated.forEach(containers::remove);
        actions.removeAll(overrides);
        return Optional.of(new JmixScreenDescriptors(found, containers, actions));
    }

    private static void bind(Map<String, String> containers, XmlElement form, XmlElement field) {
        if (!field.attribute("id").isEmpty() && !field.attribute("property").isBlank()) {
            containers.put(field.attribute("id"), form.attribute("dataContainer"));
        }
    }
}
