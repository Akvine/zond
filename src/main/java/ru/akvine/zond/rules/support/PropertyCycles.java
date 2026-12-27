package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.rules.files.ConfigKeys;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Подстановки разрешаются при чтении свойства. Сама по себе запись в файле может никогда не читаться. */
public final class PropertyCycles {
    private static final int MAX_DEPTH = 64;
    private static final int MAX_KEYS = 512;
    private static final Set<String> INJECTION = Set.of("Autowired", "Inject");
    private static final Set<String> READERS = Set.of("Environment", "ConfigurableEnvironment",
            "StandardEnvironment", "PropertyResolver", "PropertySourcesPropertyResolver");
    private final Review scan;
    private final SpringConditions conditions;
    private final Map<String, List<ValuePlaceholders.Placeholder>> references = new HashMap<>();

    private PropertyCycles(Review scan) {
        this.scan = scan;
        this.conditions = SpringConditions.of(scan.context());
    }

    public static void inspect(Review scan) {
        if (scan.context().configFiles().isEmpty()) {
            return;
        }
        PropertyCycles flow = new PropertyCycles(scan);
        for (ClassOrInterfaceDeclaration type : scan.classes().all()) {
            if (SpringBeans.isBean(type) && flow.conditions.match(type) != SpringConditions.Match.NO) {
                flow.injections(type);
            }
        }
        scan.calls("getProperty", "getRequiredProperty").forEach(flow::read);
    }

    private void injections(ClassOrInterfaceDeclaration type) {
        for (FieldDeclaration field : type.getFields()) {
            if (!field.isStatic()) {
                injection(field);
            }
        }
        List<ConstructorDeclaration> constructors = type.getConstructors();
        for (ConstructorDeclaration constructor : constructors) {
            if (constructors.size() == 1 || Annotations.hasAny(constructor, INJECTION)) {
                constructor.getParameters().forEach(this::injection);
            }
        }
        for (MethodDeclaration method : type.getMethods()) {
            if (conditions.match(method) == SpringConditions.Match.NO) {
                continue;
            }
            if (Annotations.has(method, "Bean") || !method.isStatic() && Annotations.hasAny(method, INJECTION)) {
                method.getParameters().forEach(this::injection);
            }
            if (!method.isStatic() && method.getParameters().size() == 1) {
                injection(method);
            }
        }
    }

    private void injection(NodeWithAnnotations<?> target) {
        for (AnnotationExpr annotation : target.getAnnotations()) {
            if (!ValuePlaceholders.isValue(annotation)) {
                continue;
            }
            String text = AnnotationValues.expressions(annotation, Set.of("value")).stream()
                    .findFirst().flatMap(value -> AnnotationValues.text(value, scan.classes()))
                    .orElseGet(() -> ValuePlaceholders.textOf(annotation));
            check(annotation, ValuePlaceholders.of(text));
        }
    }

    private void read(MethodCallExpr call) {
        if (call.getArguments().isEmpty() || !READERS.contains(Evidence.receiverType(call))
                || Types.isDeclaredInProject(call) || TestClasses.isInside(call)
                || Evidence.method(call).filter(m -> conditions.match(m) == SpringConditions.Match.NO).isPresent()
                || call.findAncestor(ClassOrInterfaceDeclaration.class)
                        .filter(t -> conditions.match(t) == SpringConditions.Match.NO).isPresent()) {
            return;
        }
        AnnotationValues.text(call.getArgument(0), scan.classes()).ifPresent(key ->
                check(call, List.of(new ValuePlaceholders.Placeholder(key, false))));
    }

    private void check(Node reader, List<ValuePlaceholders.Placeholder> roots) {
        Set<String> done = new HashSet<>();
        List<String> path = new ArrayList<>();
        Set<String> active = new HashSet<>();
        for (ValuePlaceholders.Placeholder root : roots) {
            if (cycle(root.key(), path, active, done)) {
                scan.report(reader, "Цепочка обязательных свойств " + String.join(" → ", path));
                return;
            }
        }
    }

    private boolean cycle(String key, List<String> path, Set<String> active, Set<String> done) {
        String name = ConfigKeys.normalize(key);
        if (done.contains(name) || done.size() >= MAX_KEYS || path.size() >= MAX_DEPTH) {
            return false;
        }
        path.add(key);
        if (!active.add(name)) {
            return true;
        }
        List<ValuePlaceholders.Placeholder> nested = references.computeIfAbsent(name, normalized ->
                conditions.rawSetting(normalized).map(ValuePlaceholders::of).orElse(List.of()));
        for (ValuePlaceholders.Placeholder child : nested) {
            if (cycle(child.key(), path, active, done)) {
                return true;
            }
        }
        path.removeLast();
        active.remove(name);
        done.add(name);
        return false;
    }
}
