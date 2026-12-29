package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.PropertyAccess;
import ru.akvine.zond.rules.support.ValuePlaceholders;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.UNKNOWN;

/** Связывает метаданные компонента Java с настройками только того приложения, где он объявлен. */
public final class DiagnosticBindings {
    private static final Set<String> CONFIG_NAMES = Set.of("name", "value");
    private static final Set<String> PREFIX_NAMES = Set.of("prefix", "value");
    private static final Set<String> READS = Set.of("getProperty", "getRequiredProperty", "getPropertyAsClass",
            "getValue", "getOptionalValue");
    private static final Set<String> ENVIRONMENTS = Set.of("Environment", "ConfigurableEnvironment",
            "StandardEnvironment", "AbstractEnvironment", "StandardServletEnvironment", "Config");
    private static final Set<String> METRICS = Set.of("boolean", "Boolean", "void", "Class");
    private static final int MAX_NESTING = 6;
    private final PrivateSettings settings;
    private final Map<TypeDeclaration<?>, Optional<String>> prefixes = new IdentityHashMap<>();
    private final Map<Node, PrivateValue> annotations = new IdentityHashMap<>();
    private final Map<TypeDeclaration<?>, Map<String, PrivateValue>> members = new IdentityHashMap<>();

    public DiagnosticBindings(List<ConfigFile> files) {
        this.settings = new PrivateSettings(files);
    }

    public PrivateValue annotation(Node declaration) {
        if (declaration == null) {
            return UNKNOWN;
        }
        return annotations.computeIfAbsent(declaration, this::fromAnnotation);
    }

    public PrivateValue fromAnnotation(Node declaration) {
        Node source = declaration instanceof VariableDeclarator variable
                ? variable.getParentNode().orElse(variable) : declaration;
        if (!(source instanceof NodeWithAnnotations<?> annotated)) {
            return UNKNOWN;
        }
        for (AnnotationExpr annotation : annotated.getAnnotations()) {
            if (ValuePlaceholders.isValue(annotation)) {
                String text = ValuePlaceholders.textOf(annotation);
                return settings.template(text);
            }
            if (CredentialInjection.microProfile(annotation)) {
                for (Expression attribute : AnnotationValues.expressions(annotation, CONFIG_NAMES)) {
                    String key = LogBindings.text(attribute).orElse("");
                    PrivateValue linked = settings.setting(key);
                    if (linked.disclosed()) {
                        return linked;
                    }
                }
            }
        }
        return DiagnosticSources.annotation(declaration);
    }

    public PrivateValue setting(MethodCallExpr method) {
        if (settings.empty()) {
            return UNKNOWN;
        }
        return settings.setting(readKey(method));
    }

    public static String readKey(MethodCallExpr method) {
        if (!READS.contains(method.getNameAsString()) || method.getArguments().isEmpty() || method.getScope().isEmpty()) {
            return "";
        }
        Expression scope = method.getScope().get();
        String type = LocalTypes.typeOf(scope).orElse("");
        if (!ENVIRONMENTS.contains(type) || DiagnosticMethods.owner(scope).isPresent()) {
            return "";
        }
        return LogBindings.text(method.getArgument(0)).orElse("");
    }

    public PrivateValue property(Expression expression) {
        Expression receiver;
        if (expression instanceof MethodCallExpr call) {
            if (!call.getArguments().isEmpty() || call.getScope().isEmpty()) {
                return UNKNOWN;
            }
            receiver = call.getScope().get();
        } else if (expression.isFieldAccessExpr()) {
            receiver = expression.asFieldAccessExpr().getScope();
        } else {
            return UNKNOWN;
        }
        String name = DiagnosticLabels.name(expression);
        if (name.isBlank()) {
            return UNKNOWN;
        }
        Optional<TypeDeclaration<?>> owner = DiagnosticMethods.owner(receiver);
        if (owner.isPresent()) {
            PrivateValue value = member(owner.get(), name);
            if (value.disclosed()) {
                return value;
            }
        }
        if (settings.empty() || !(receiver.isFieldAccessExpr() || receiver.isMethodCallExpr())) {
            return UNKNOWN;
        }
        return nested(receiver, name, 0);
    }

    public PrivateValue nested(Expression receiver, String suffix, int depth) {
        if (depth >= MAX_NESTING) {
            return UNKNOWN;
        }
        Expression parent;
        String name;
        if (receiver instanceof MethodCallExpr method && method.getScope().isPresent() && method.getArguments().isEmpty()) {
            parent = method.getScope().get();
            name = PropertyAccess.readProperty(method).orElse(method.getNameAsString());
        } else if (receiver.isFieldAccessExpr()) {
            parent = receiver.asFieldAccessExpr().getScope();
            name = receiver.asFieldAccessExpr().getNameAsString();
        } else {
            return UNKNOWN;
        }
        String key = name + "." + suffix;
        Optional<String> prefix = DiagnosticMethods.owner(parent).flatMap(this::prefix);
        if (prefix.isPresent()) {
            return settings.setting(qualified(prefix.get(), key));
        }
        return nested(parent, key, depth + 1);
    }

    public PrivateValue member(TypeDeclaration<?> owner, String name) {
        return members.computeIfAbsent(owner, ignored -> new HashMap<>())
                .computeIfAbsent(name, field -> inspect(owner, field));
    }

    public PrivateValue inspect(TypeDeclaration<?> owner, String name) {
        Node declaration = null;
        if (owner instanceof RecordDeclaration record) {
            for (Parameter component : record.getParameters()) {
                if (component.getNameAsString().equals(name) && !METRICS.contains(LocalTypes.typeName(component.getType()))) {
                    declaration = component;
                    break;
                }
            }
        }
        if (declaration == null) {
            declaration = owner.getFieldByName(name).filter(field -> !field.isStatic())
                    .flatMap(field -> field.getVariables().stream()
                            .filter(variable -> name.equals(variable.getNameAsString())
                                    && !METRICS.contains(LocalTypes.typeName(variable.getType()))).findFirst())
                    .orElse(null);
        }
        String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (MethodDeclaration method : owner.getMethodsByName(getter)) {
            if (!method.isStatic() && method.getParameters().isEmpty() && !METRICS.contains(LocalTypes.typeName(method.getType()))) {
                PrivateValue annotated = annotation(method);
                if (annotated.disclosed()) {
                    return annotated;
                }
            }
        }
        if (declaration == null) {
            return UNKNOWN;
        }
        PrivateValue direct = annotation(declaration);
        if (direct.disclosed() || settings.empty()) {
            return direct;
        }
        return prefix(owner).map(value -> settings.setting(qualified(value, name))).orElse(UNKNOWN);
    }

    public Optional<String> prefix(TypeDeclaration<?> type) {
        return prefixes.computeIfAbsent(type, DiagnosticBindings::configurationPrefix);
    }

    public static String qualified(String prefix, String name) {
        return prefix.isBlank() ? name : prefix + "." + name;
    }

    public static Optional<String> configurationPrefix(TypeDeclaration<?> type) {
        for (AnnotationExpr annotation : type.getAnnotations()) {
            if (!annotation.getName().getIdentifier().equals("ConfigurationProperties")
                    || !AnnotationOrigin.matches(annotation, "org.springframework.boot.context.properties")) {
                continue;
            }
            List<Expression> attributes = AnnotationValues.expressions(annotation, PREFIX_NAMES);
            if (attributes.isEmpty()) {
                return Optional.of("");
            }
            return LogBindings.text(attributes.getFirst());
        }
        return Optional.empty();
    }
}
