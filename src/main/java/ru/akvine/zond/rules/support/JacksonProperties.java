package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Optional;
import java.util.Set;

/** Чтение и запись одного свойства JSON. У @JsonProperty и @JsonIgnoreProperties они независимы. */
public final class JacksonProperties {
    public enum Direction {
        INPUT, OUTPUT
    }

    private static final String JACKSON = "com.fasterxml.jackson.annotation";
    private static final Set<String> VALUE = Set.of("value");
    private static final Set<String> ACCESS = Set.of("access");
    private static final Set<String> WRITERS = Set.of("Data", "Setter", "Getter");

    private JacksonProperties() {
    }

    public static Optional<AnnotationExpr> annotation(NodeWithAnnotations<?> target, String name) {
        return Annotations.find(target, name).filter(value -> AnnotationOrigin.matches(value, JACKSON)
                && ProjectDeclarations.of(value).annotation(value).isEmpty());
    }

    public static boolean option(AnnotationExpr annotation, String name, boolean fallback) {
        return AnnotationValues.expressions(annotation, Set.of(name)).stream()
                .map(ConstantValues::condition).flatMap(Optional::stream).findFirst().orElse(fallback);
    }

    public static String text(Expression value) {
        return ConstantValues.evaluate(value).filter(String.class::isInstance)
                .map(String.class::cast).orElse("");
    }

    public static boolean excluded(TypeDeclaration<?> owner, String name, Direction direction) {
        AnnotationExpr include = annotation(owner, "JsonIncludeProperties").orElse(null);
        if (include != null && AnnotationValues.expressions(include, VALUE).stream()
                .map(JacksonProperties::text).noneMatch(name::equals)) {
            return true;
        }
        AnnotationExpr ignore = annotation(owner, "JsonIgnoreProperties").orElse(null);
        String allowed = direction == Direction.INPUT ? "allowSetters" : "allowGetters";
        return ignore != null && !option(ignore, allowed, false)
                && AnnotationValues.expressions(ignore, VALUE).stream().map(JacksonProperties::text)
                .anyMatch(name::equals);
    }

    public static boolean ignored(NodeWithAnnotations<?> member) {
        return annotation(member, "JsonIgnore").filter(ignore -> option(ignore, "value", true)).isPresent();
    }

    public static boolean explicit(NodeWithAnnotations<?> member, Direction direction) {
        return annotation(member, "JsonProperty").isPresent()
                || annotation(member, direction == Direction.INPUT ? "JsonSetter" : "JsonGetter").isPresent();
    }

    public static boolean hidden(TypeDeclaration<?> owner, NodeWithAnnotations<?> member, String name,
                                 Direction direction) {
        String suffix = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        String getter = owner instanceof RecordDeclaration ? name : "get" + suffix;
        String setter = "set" + suffix;
        Binding binding = new Binding(direction, name);
        String mapping = direction == Direction.OUTPUT ? "JsonGetter" : "JsonSetter";
        binding.add(member, true, member instanceof MethodDeclaration ? mapping : "JsonProperty");
        boolean accessors = false;
        DeclaredMembers declarations = DeclaredMembers.of(owner);
        for (MethodDeclaration method : declarations.methods(getter)) {
            if (!method.isStatic() && method.getParameters().isEmpty()) {
                binding.add(method, direction == Direction.OUTPUT, "JsonGetter");
                accessors |= method.isPublic();
            }
        }
        for (MethodDeclaration method : declarations.methods(setter)) {
            if (!method.isStatic() && method.getParameters().size() == 1) {
                binding.add(method, direction == Direction.INPUT, "JsonSetter");
                accessors |= method.isPublic() && direction == Direction.INPUT;
            }
        }
        if (binding.blocked || binding.ignored && !binding.explicit || excluded(owner, binding.name, direction)) {
            return true;
        }
        return member instanceof FieldDeclaration field && field.isTransient() && !binding.explicit && !accessors
                && !Annotations.hasAny(field, WRITERS) && !Annotations.hasAny(owner, WRITERS);
    }

    /** Jackson собирает поле, геттер и сеттер в одно свойство до применения правил видимости. */
    public static final class Binding {
        private final Direction direction;
        private String name;
        private boolean ignored;
        private boolean explicit;
        private boolean blocked;

        public Binding(Direction direction, String name) {
            this.direction = direction;
            this.name = name;
        }

        public void add(NodeWithAnnotations<?> member, boolean relevant, String accessor) {
            if (member.getAnnotations().isEmpty()) {
                return;
            }
            if (JacksonProperties.ignored(member)) {
                ignored = true;
                return;
            }
            AnnotationExpr property = annotation(member, "JsonProperty").orElse(null);
            if (property != null) {
                String denied = direction == Direction.INPUT ? "READ_ONLY" : "WRITE_ONLY";
                blocked |= AnnotationValues.expressions(property, ACCESS).stream().map(LibrarySymbols::constantName)
                        .anyMatch(denied::equals);
            }
            AnnotationExpr mapping = property == null ? annotation(member, accessor).orElse(null) : property;
            if (mapping != null) {
                explicit |= relevant;
                name = AnnotationValues.expressions(mapping, VALUE).stream().map(JacksonProperties::text)
                        .filter(value -> !value.isBlank()).findFirst().orElse(name);
            }
        }
    }
}
