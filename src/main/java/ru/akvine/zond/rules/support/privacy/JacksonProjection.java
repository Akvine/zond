package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.JacksonProperties;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.PropertyAccess;
import ru.akvine.zond.rules.support.privacy.RenderProjection.Field;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static ru.akvine.zond.rules.support.JacksonProperties.Direction.OUTPUT;

/** Проекция объекта при стандартной сериализации Jackson без пользовательского модуля. */
public final class JacksonProjection {
    public record Accessor(String property, MethodDeclaration method) {
    }

    private final TypeDeclaration<?> owner;
    private final TypeDeclaration<?> view;
    private final DiagnosticFlow probe;
    private final String fields;
    private final String getters;
    private final Field valueField;
    private final MethodDeclaration valueMethod;
    private final List<Accessor> properties = new ArrayList<>();

    public JacksonProjection(TypeDeclaration<?> owner, List<Field> members, DiagnosticFlow probe) {
        this(owner, members, probe, null);
    }

    public JacksonProjection(TypeDeclaration<?> owner, List<Field> members, DiagnosticFlow probe, TypeDeclaration<?> view) {
        this.owner = owner;
        this.view = view;
        this.probe = probe;
        AnnotationExpr detect = JacksonProperties.annotation(owner, "JsonAutoDetect").orElse(null);
        fields = visibility(detect, "fieldVisibility");
        getters = visibility(detect, "getterVisibility");
        valueField = members.stream().filter(field -> singleValue(field.annotations())).findFirst().orElse(null);
        MethodDeclaration single = null;
        for (MethodDeclaration method : owner.getMethods()) {
            if (method.isStatic() || !method.getParameters().isEmpty() || method.getType().isVoidType()) {
                continue;
            }
            if (singleValue(method)) {
                single = method;
                continue;
            }
            Optional<String> name = PropertyAccess.readProperty(method.getNameAsString());
            if (name.isEmpty() && !JacksonProperties.explicit(method, OUTPUT) || !visible(method)) {
                continue;
            }
            String property = name.orElse(method.getNameAsString());
            NodeWithAnnotations<?> declaration = owner.getFieldByName(property)
                    .<NodeWithAnnotations<?>>map(field -> field).orElse(method);
            if (!JacksonProperties.hidden(owner, declaration, property, OUTPUT)
                    && JacksonViews.visible(view, owner, declaration, method)) {
                properties.add(new Accessor(property, method));
            }
        }
        valueMethod = single;
    }

    public static boolean singleValue(NodeWithAnnotations<?> declaration) {
        return JacksonProperties.annotation(declaration, "JsonValue")
                .filter(annotation -> JacksonProperties.option(annotation, "value", true)).isPresent()
                && !JacksonProperties.ignored(declaration);
    }

    public static String visibility(AnnotationExpr detect, String option) {
        if (detect == null) {
            return "DEFAULT";
        }
        return AnnotationValues.expressions(detect, Set.of(option)).stream()
                .map(LibrarySymbols::constantName).findFirst().orElse("DEFAULT");
    }

    public static boolean visible(String policy, boolean isPublic, boolean isProtected, boolean isPrivate) {
        return switch (policy) {
            case "ANY" -> true;
            case "NONE" -> false;
            case "NON_PRIVATE" -> !isPrivate;
            case "PROTECTED_AND_PUBLIC" -> isPublic || isProtected;
            default -> isPublic;
        };
    }

    public boolean visible(MethodDeclaration method) {
        return !JacksonProperties.ignored(method) && (JacksonProperties.explicit(method, OUTPUT)
                || visible(getters, method.isPublic(), method.isProtected(), method.isPrivate()));
    }

    public boolean hasSingleValue() {
        return valueField != null || valueMethod != null;
    }

    public boolean singleValueUses(RenderMember member) {
        if (valueMethod != null) {
            return probe.projects(valueMethod, member);
        }
        return valueField != null && valueField.member().declaration() == member.declaration();
    }

    /** Второй геттер может отдельно публиковать значение скрытого поля. */
    public boolean computed(RenderMember member) {
        for (Accessor accessor : properties) {
            if (!accessor.property().equals(member.name()) && probe.projects(accessor.method(), member)) {
                return true;
            }
        }
        return false;
    }

    public boolean excludes(Field inherited) {
        return JacksonProperties.hidden(owner, inherited.annotations(), inherited.member().name(), OUTPUT);
    }

    public boolean field(Field field, RenderMember member, Optional<MethodDeclaration> getter) {
        if (!JacksonViews.visible(view, owner, field.annotations(), getter.orElse(null))) {
            return false;
        }
        if (getter.isPresent() && visible(getter.get())) {
            return probe.projects(getter.get(), member);
        }
        if (field.component() || JacksonProperties.explicit(field.annotations(), OUTPUT)) {
            return true;
        }
        if (!(field.annotations() instanceof FieldDeclaration declaration)) {
            return false;
        }
        GeneratedGetter generated = getter.isEmpty() ? GeneratedGetter.of(owner, declaration, member.name())
                : GeneratedGetter.ABSENT;
        if (generated == GeneratedGetter.IGNORED) {
            return false;
        }
        if (generated == GeneratedGetter.VISIBLE && !getters.equals("NONE")) {
            return true;
        }
        return !declaration.isTransient()
                && visible(fields, declaration.isPublic(), declaration.isProtected(), declaration.isPrivate());
    }
}
