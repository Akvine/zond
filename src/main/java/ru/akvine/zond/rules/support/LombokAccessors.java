package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.PrimitiveType;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Индекс методов, которые Lombok сгенерирует для полей одного класса. */
public final class LombokAccessors {
    private static final DataKey<LombokAccessors> KEY = new DataKey<>() {};
    private static final LombokAccessors EMPTY = new LombokAccessors();
    private final Map<String, Type> getters = new HashMap<>();
    private final Set<String> chained = new HashSet<>();
    private final Set<FieldDeclaration> setters = Collections.newSetFromMap(new IdentityHashMap<>());

    private LombokAccessors() {
    }

    private LombokAccessors(TypeDeclaration<?> owner) {
        ru.akvine.zond.loaders.GeneratedImplementations.getters(owner).forEach((method, name) ->
                owner.getFieldByName(name).ifPresent(field -> field.getVariables().stream()
                        .filter(variable -> variable.getNameAsString().equals(name))
                        .findFirst().ifPresent(variable -> getters.put(method, variable.getType()))));
        boolean classGetter = enabled(owner, "Getter", has(owner, "Data") || has(owner, "Value"));
        boolean classSetter = enabled(owner, "Setter", has(owner, "Data"));
        Options defaults = Options.forType(owner);
        for (FieldDeclaration field : owner.getFields()) {
            if (field.isStatic()) {
                continue;
            }
            boolean getter = enabled(field, "Getter", classGetter);
            boolean setter = !field.isFinal() && enabled(field, "Setter", classSetter);
            if (!getter && !setter) {
                continue;
            }
            Options options = Options.read(field, defaults);
            for (VariableDeclarator variable : field.getVariables()) {
                String name = options.property(variable.getNameAsString());
                if (name.isEmpty()) {
                    continue;
                }
                Type type = variable.getType();
                boolean primitiveBoolean = type.isPrimitiveType()
                        && type.asPrimitiveType().getType() == PrimitiveType.Primitive.BOOLEAN;
                // Для boolean isReady JavaBeans использует isReady() и setReady(...).
                boolean hasIs = primitiveBoolean && name.startsWith("is") && name.length() > 2
                        && !Character.isLowerCase(name.charAt(2));
                String suffix = hasIs ? name.substring(2) : Character.toUpperCase(name.charAt(0)) + name.substring(1);
                if (getter) {
                    String method = options.fluent ? name : (primitiveBoolean ? "is" : "get") + suffix;
                    getters.putIfAbsent(method, type);
                }
                if (setter) {
                    setters.add(field);
                    if (options.chain.orElse(options.fluent)) {
                        chained.add(options.fluent ? name : "set" + suffix);
                    }
                }
            }
        }
    }

    public static LombokAccessors of(TypeDeclaration<?> owner) {
        synchronized (owner) {
            if (!owner.containsData(KEY)) {
                LombokAccessors index = new LombokAccessors(owner);
                owner.setData(KEY, index.getters.isEmpty() && index.setters.isEmpty() ? EMPTY : index);
            }
            return owner.getData(KEY);
        }
    }

    public Optional<Type> getter(String name) {
        return Optional.ofNullable(getters.get(name));
    }

    public boolean chainedSetter(String name) {
        return chained.contains(name);
    }

    public boolean hasSetter(FieldDeclaration field) {
        return setters.contains(field);
    }

    public static boolean has(NodeWithAnnotations<?> node, String name) {
        return Annotations.find(node, name)
                .filter(annotation -> AnnotationOrigin.matches(annotation, "lombok")).isPresent();
    }

    public static boolean enabled(NodeWithAnnotations<?> node, String name, boolean inherited) {
        AnnotationExpr annotation = Annotations.find(node, name)
                .filter(candidate -> AnnotationOrigin.matches(candidate, "lombok")).orElse(null);
        if (annotation == null) {
            return inherited;
        }
        for (Expression access : AnnotationValues.expressions(annotation, Set.of("value"))) {
            if (access.isNameExpr() && access.asNameExpr().getNameAsString().equals("NONE")
                    || access.isFieldAccessExpr() && access.asFieldAccessExpr().getNameAsString().equals("NONE")) {
                return false;
            }
        }
        return true;
    }

    public record Options(boolean fluent, Optional<Boolean> chain, List<String> prefixes) {
        public static Options forType(TypeDeclaration<?> owner) {
            List<TypeDeclaration<?>> hierarchy = new ArrayList<>();
            for (Node node = owner; node != null; node = node.getParentNode().orElse(null)) {
                if (node instanceof TypeDeclaration<?> type) {
                    hierarchy.add(type);
                }
            }
            Options result = new Options(false, Optional.empty(), List.of(""));
            for (TypeDeclaration<?> type : hierarchy.reversed()) {
                result = read(type, result);
            }
            return result;
        }

        public static Options read(NodeWithAnnotations<?> node, Options inherited) {
            AnnotationExpr annotation = Annotations.find(node, "Accessors")
                    .filter(candidate -> AnnotationOrigin.matches(candidate, "lombok.experimental")).orElse(null);
            if (annotation == null) {
                return inherited;
            }
            boolean fluent = flag(annotation, "fluent").orElse(inherited.fluent);
            Optional<Boolean> chain = flag(annotation, "chain").or(inherited::chain);
            List<Expression> configured = AnnotationValues.expressions(annotation, Set.of("prefix"));
            List<String> prefixes = new ArrayList<>();
            for (Expression expression : configured) {
                if (expression.isStringLiteralExpr()) {
                    prefixes.add(expression.asStringLiteralExpr().asString());
                }
            }
            return new Options(fluent, chain, configured.isEmpty() ? inherited.prefixes : List.copyOf(prefixes));
        }

        public static Optional<Boolean> flag(AnnotationExpr annotation, String name) {
            return AnnotationValues.expressions(annotation, Set.of(name)).stream()
                    .filter(Expression::isBooleanLiteralExpr)
                    .map(value -> value.asBooleanLiteralExpr().getValue())
                    .findFirst();
        }

        public String property(String field) {
            for (String prefix : prefixes) {
                if (prefix.isEmpty()) {
                    return field;
                }
                if (!field.startsWith(prefix) || field.length() == prefix.length()) {
                    continue;
                }
                char first = field.charAt(prefix.length());
                if (Character.isLetter(prefix.charAt(prefix.length() - 1)) && Character.isLowerCase(first)) {
                    continue;
                }
                return Character.toLowerCase(first) + field.substring(prefix.length() + 1);
            }
            return "";
        }
    }
}
