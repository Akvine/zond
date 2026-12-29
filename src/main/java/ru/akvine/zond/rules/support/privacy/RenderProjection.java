package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.JacksonProperties;
import ru.akvine.zond.rules.support.LombokEntityMethods;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.Member;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static ru.akvine.zond.rules.support.LombokEntityMethods.STRING;

/** Контракт одного способа вывода объекта. Аннотация Jackson не скрывает поле в toString() и наоборот. */
public final class RenderProjection {
    public record Field(Member member, Type type, NodeWithAnnotations<?> annotations, boolean component) {
    }

    private static final Set<String> GENERATORS = Set.of("Data", "ToString", "Value");
    private static final Set<String> GETTERS = Set.of("Data", "Getter", "Value");
    private final TypeDeclaration<?> owner;
    private final RenderFormat format;
    private final DiagnosticFlow probe;
    private final List<MethodDeclaration> custom;
    private final boolean lombok;
    private final Set<String> included;
    private final boolean useGetters;

    public RenderProjection(TypeDeclaration<?> owner, RenderFormat format, DiagnosticFlow probe) {
        this.owner = owner;
        this.format = format;
        this.probe = probe;
        this.lombok = owner instanceof ClassOrInterfaceDeclaration type && generated(type);
        this.included = lombok ? LombokEntityMethods.includedFields(owner.asClassOrInterfaceDeclaration(), STRING)
                : Set.of();
        this.useGetters = lombok && !option(owner, "ToString", "doNotUseGetters", false);
        this.custom = owner.getMethods().stream().filter(method -> LombokEntityMethods.implementsMethod(method, STRING)
                || lombok && !method.isStatic() && method.getParameters().isEmpty()
                && LombokEntityMethods.marked(method, STRING, "Include")).toList();
    }

    public static boolean generated(ClassOrInterfaceDeclaration type) {
        return lombok(type, GENERATORS) && LombokEntityMethods.generated(type, STRING);
    }

    public static boolean lombok(NodeWithAnnotations<?> target, Set<String> names) {
        return target.getAnnotations().stream().anyMatch(annotation -> names.contains(annotation.getName().getIdentifier())
                && AnnotationOrigin.matches(annotation, "lombok"));
    }

    public List<Field> fields() {
        List<Field> result = new ArrayList<>();
        if (owner instanceof RecordDeclaration record) {
            for (Parameter parameter : record.getParameters()) {
                result.add(new Field(new Member(owner, parameter, parameter.getNameAsString()),
                        parameter.getType(), parameter, true));
            }
        }
        for (FieldDeclaration field : owner.getFields()) {
            if (field.isStatic() && format != RenderFormat.TEXT) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                result.add(new Field(new Member(owner, variable, variable.getNameAsString()),
                        variable.getType(), field, false));
            }
        }
        return result;
    }

    public boolean visible(Field field) {
        return switch (format) {
            case TEXT -> text(field);
            case JACKSON -> jackson(field);
            case GSON -> !(field.annotations() instanceof FieldDeclaration declaration && declaration.isTransient());
        };
    }

    public boolean includesParent() {
        return format != RenderFormat.TEXT || lombok && option(owner, "ToString", "callSuper", false);
    }

    public boolean text(Field field) {
        for (MethodDeclaration method : custom) {
            if (probe.projects(method, field.member())) {
                return true;
            }
        }
        if (field.component()) {
            // Сгенерированный метод record берёт значение поля напрямую. Обычный массив выводит свою идентичность.
            return custom.isEmpty() && !field.type().isArrayType();
        }
        if (!lombok || !included.contains(field.member().name())) {
            return false;
        }
        Optional<MethodDeclaration> getter = useGetters ? getter(field) : Optional.empty();
        return getter.isEmpty() || probe.projects(getter.get(), field.member());
    }

    public Optional<MethodDeclaration> getter(Field field) {
        String name = field.member().name();
        String accessor = field.component() ? name : "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        return owner.getMethodsByName(accessor).stream()
                .filter(method -> method.getParameters().isEmpty() && !method.isStatic()).findFirst();
    }

    public boolean jackson(Field field) {
        Optional<MethodDeclaration> getter = getter(field);
        if (JacksonProperties.hidden(owner, field.annotations(), field.member().name(),
                JacksonProperties.Direction.OUTPUT)) {
            return false;
        }
        if (getter.isPresent() && (getter.get().isPublic() || explicit(getter.get()))) {
            return probe.projects(getter.get(), field.member());
        }
        if (field.component() || explicit(field.annotations())) {
            return true;
        }
        return field.annotations() instanceof FieldDeclaration declaration && !declaration.isTransient()
                && (declaration.isPublic() || lombok(declaration, GETTERS) || lombok(owner, GETTERS));
    }

    public boolean excludesInherited(Field inherited) {
        return JacksonProperties.hidden(owner, inherited.annotations(), inherited.member().name(),
                JacksonProperties.Direction.OUTPUT);
    }

    public static boolean explicit(NodeWithAnnotations<?> target) {
        return JacksonProperties.explicit(target, JacksonProperties.Direction.OUTPUT);
    }

    public static boolean option(NodeWithAnnotations<?> target, String name, String key, boolean fallback) {
        return Annotations.find(target, name).stream()
                .flatMap(annotation -> AnnotationValues.expressions(annotation, Set.of(key)).stream())
                .map(ConstantValues::condition).flatMap(Optional::stream).findFirst().orElse(fallback);
    }
}
