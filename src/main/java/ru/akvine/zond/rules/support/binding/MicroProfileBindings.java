package ru.akvine.zond.rules.support.binding;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.TestClasses;

import java.beans.Introspector;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Имена настроек MicroProfile Config и интерфейсов SmallRye. Значения из окружения процесса Zond не читаются. */
public record MicroProfileBindings(List<Usage> usages) {
    private static final String MICROPROFILE = "org.eclipse.microprofile.config.inject";
    private static final String SMALLRYE = "io.smallrye.config";
    private static final Set<String> OPTIONAL = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble",
            "Provider", "Supplier", "ConfigValue");
    private static final Set<String> CONTAINER = Set.of("Map", "List", "Set", "Collection");
    private static final Pattern WORD = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");
    private static final int MAX_DEPTH = 10;

    public record Usage(Node source, String key, boolean required, boolean prefix) {
    }

    public static MicroProfileBindings of(ScanContext context) {
        return context.indexes().module(MicroProfileBindings.class, () -> build(context));
    }

    private static MicroProfileBindings build(ScanContext context) {
        List<Usage> usages = new ArrayList<>();
        ProjectClasses classes = ProjectClasses.of(context.sources());
        for (SourceFile source : context.sources()) {
            for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
                String name = annotation.getName().getIdentifier();
                if (name.equals("ConfigProperty") && AnnotationOrigin.matches(annotation, MICROPROFILE)
                        && !TestClasses.isInside(annotation)) {
                    inject(annotation, classes, usages);
                } else if (name.equals("ConfigMapping") && AnnotationOrigin.matches(annotation, SMALLRYE)
                        && annotation.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type
                        && type.isInterface() && !TestClasses.isInside(type)) {
                    String prefix = member(annotation, "prefix", classes).orElse("");
                    if (!prefix.equals("?")) {
                        Mapping mapping = new Mapping(classes, annotation, usages);
                        mapping.read(type, prefix, true, 0);
                    }
                }
            }
        }
        return new MicroProfileBindings(List.copyOf(usages));
    }

    private static void inject(AnnotationExpr annotation, ProjectClasses classes, List<Usage> usages) {
        Node node = annotation.getParentNode().orElse(null);
        String variable;
        Type type;
        if (node instanceof FieldDeclaration field && !field.isStatic() && field.getVariables().size() == 1) {
            VariableDeclarator first = field.getVariable(0);
            variable = first.getNameAsString();
            type = first.getType();
        } else if (node instanceof Parameter parameter) {
            variable = parameter.getNameAsString();
            type = parameter.getType();
        } else {
            return;
        }
        String key = member(annotation, "name", classes).orElse("");
        if (key.isEmpty()) {
            key = annotation.findAncestor(ClassOrInterfaceDeclaration.class)
                    .flatMap(owner -> owner.getFullyQualifiedName()).map(owner -> owner + "." + variable).orElse("");
        }
        if (key.isBlank() || key.equals("?")) {
            return;
        }
        boolean required = !OPTIONAL.contains(LocalTypes.typeName(type))
                && member(annotation, "defaultValue", classes).orElse("").isEmpty();
        usages.add(new Usage(annotation, key, required, type.isArrayType() || CONTAINER.contains(LocalTypes.typeName(type))));
    }

    private static Optional<String> member(AnnotationExpr annotation, String name, ProjectClasses classes) {
        return Queries.member(annotation, name).map(value -> AnnotationValues.text(value, classes).orElse("?"));
    }

    public static final class Mapping {
        private final ProjectClasses classes;
        private final List<Usage> usages;
        private final Set<ClassOrInterfaceDeclaration> active = Collections.newSetFromMap(new IdentityHashMap<>());
        private final String strategy;
        private final boolean beans;
        private int remaining = 512;

        private Mapping(ProjectClasses classes, AnnotationExpr annotation, List<Usage> usages) {
            this.classes = classes;
            this.usages = usages;
            strategy = Queries.member(annotation, "namingStrategy").map(Expression::toString).orElse("KEBAB_CASE");
            beans = Queries.member(annotation, "beanStyleGetters").flatMap(ConstantValues::condition).orElse(false);
        }

        private void read(ClassOrInterfaceDeclaration type, String prefix, boolean required, int depth) {
            if (depth >= MAX_DEPTH || remaining-- <= 0 || !active.add(type)) {
                return;
            }
            type.getExtendedTypes().forEach(parent -> classes.resolve(parent)
                    .ifPresent(base -> read(base, prefix, required, depth + 1)));
            for (MethodDeclaration method : type.getMethods()) {
                if (method.isPrivate() || method.isStatic() || method.getBody().isPresent()
                        || !method.getParameters().isEmpty() || method.getType().isVoidType()) {
                    continue;
                }
                String name = propertyName(method);
                if (name.equals("?")) {
                    continue;
                }
                String key = prefix.isEmpty() ? name : name.isEmpty() ? prefix : prefix + "." + name;
                Type result = method.getType();
                boolean mandatory = required && !OPTIONAL.contains(LocalTypes.typeName(result))
                        && setting(method, "WithDefault").isEmpty();
                if (result.isClassOrInterfaceType() && LocalTypes.typeName(result).equals("Optional")) {
                    result = result.asClassOrInterfaceType().getTypeArguments().filter(list -> !list.isEmpty())
                            .map(list -> list.get(0)).orElse(result);
                }
                ClassOrInterfaceDeclaration nested = result.isClassOrInterfaceType()
                        ? classes.resolve(result.asClassOrInterfaceType()).filter(ClassOrInterfaceDeclaration::isInterface)
                        .orElse(null) : null;
                if (nested != null && setting(method, "WithConverter").isEmpty()) {
                    read(nested, key, mandatory, depth + 1);
                } else if (!key.isEmpty()) {
                    boolean group = result.isArrayType() || CONTAINER.contains(LocalTypes.typeName(result));
                    usages.add(new Usage(method, key, mandatory && !LocalTypes.typeName(result).equals("Map"), group));
                }
            }
            active.remove(type);
        }

        private String propertyName(MethodDeclaration method) {
            if (setting(method, "WithParentName").isPresent()) {
                return "";
            }
            Optional<AnnotationExpr> renamed = setting(method, "WithName");
            if (renamed.isPresent()) {
                return AnnotationValues.keys(renamed.get(), Set.of("value"), classes).stream()
                        .filter(value -> !value.startsWith("<")).findFirst().orElse("?");
            }
            String name = method.getNameAsString();
            if (beans && name.startsWith("get") && name.length() > 3) {
                name = Introspector.decapitalize(name.substring(3));
            } else if (beans && name.startsWith("is") && name.length() > 2) {
                name = Introspector.decapitalize(name.substring(2));
            }
            if (strategy.endsWith("VERBATIM")) {
                return name;
            }
            String separator = strategy.endsWith("SNAKE_CASE") ? "_" : "-";
            return WORD.matcher(name).replaceAll(separator).toLowerCase(Locale.ROOT);
        }

        private Optional<AnnotationExpr> setting(MethodDeclaration method, String name) {
            return Annotations.find(method, name).filter(a -> AnnotationOrigin.matches(a, SMALLRYE));
        }
    }
}
