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
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LombokEntityMethods;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ru.akvine.zond.rules.support.LombokEntityMethods.STRING;

/** Контракт одного способа вывода объекта. Аннотация Jackson не скрывает поле в toString() и наоборот. */
public final class RenderProjection {
    public record Field(RenderMember member, Type type, NodeWithAnnotations<?> annotations, boolean component) {
    }

    private static final Set<String> GENERATORS = Set.of("Data", "ToString", "Value");
    private final TypeDeclaration<?> owner;
    private final RenderFormat format;
    private final DiagnosticFlow probe;
    private final TextContract text;
    private final JacksonProjection json;
    private Boolean parentText;
    private final List<Field> fields;
    private final Map<Field, Boolean> visibility = new IdentityHashMap<>();

    public RenderProjection(TypeDeclaration<?> owner, RenderFormat format, DiagnosticFlow probe) {
        this.owner = owner;
        this.format = format;
        this.probe = probe;
        this.fields = List.copyOf(collectFields(owner, format));
        this.json = format.jackson() ? new JacksonProjection(owner, fields, probe, format.view()) : null;
        this.text = TextContract.of(owner);
    }

    /** Явные и сгенерированные части toString используются и для проверки содержимого, и для проверки алфавита. */
    public record TextContract(boolean generated, boolean useGetters, boolean callSuper, Set<String> included,
                               List<MethodDeclaration> methods) {
        public static TextContract of(TypeDeclaration<?> owner) {
            boolean generated = owner instanceof ClassOrInterfaceDeclaration type && RenderProjection.generated(type);
            Set<String> included = generated ? LombokEntityMethods.directFields(owner.asClassOrInterfaceDeclaration(), STRING)
                    : Set.of();
            boolean getters = generated && !option(owner, "ToString", "doNotUseGetters", false);
            List<MethodDeclaration> methods = owner.getMethods().stream()
                    .filter(method -> LombokEntityMethods.implementsMethod(method, STRING)
                            || generated && !method.isStatic() && method.getParameters().isEmpty()
                            && LombokEntityMethods.marked(method, STRING, "Include")).toList();
            return new TextContract(generated, getters, generated && option(owner, "ToString", "callSuper", false),
                    included, methods);
        }

        public boolean contains(Field field) {
            if (field.component()) {
                return methods.isEmpty() && !field.type().isArrayType();
            }
            return generated && included.contains(field.member().name());
        }
    }

    public static boolean generated(ClassOrInterfaceDeclaration type) {
        return lombok(type, GENERATORS) && LombokEntityMethods.generated(type, STRING);
    }

    public static boolean lombok(NodeWithAnnotations<?> target, Set<String> names) {
        return target.getAnnotations().stream().anyMatch(annotation -> names.contains(annotation.getName().getIdentifier())
                && AnnotationOrigin.matches(annotation, "lombok"));
    }

    public List<Field> fields() {
        return fields;
    }

    public static List<Field> collectFields(TypeDeclaration<?> owner, RenderFormat format) {
        List<Field> result = new ArrayList<>();
        if (owner instanceof RecordDeclaration record) {
            for (Parameter parameter : record.getParameters()) {
                result.add(new Field(new RenderMember(owner, parameter, parameter.getNameAsString()),
                        parameter.getType(), parameter, true));
            }
        }
        for (FieldDeclaration field : owner.getFields()) {
            if (field.isStatic() && format != RenderFormat.TEXT) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                result.add(new Field(new RenderMember(owner, variable, variable.getNameAsString()),
                        variable.getType(), field, false));
            }
        }
        return result;
    }

    public boolean expandsArray(Field field) {
        return format != RenderFormat.TEXT || text.generated() && field.type().isArrayType();
    }

    public boolean visible(Field field) {
        return visibility.computeIfAbsent(field, candidate -> included(candidate, List.of()));
    }

    /** Каждый фактический класс имеет свою реализацию геттера, даже при общем предке. */
    public boolean visible(Field field, List<RenderProjection> children) {
        if (children.isEmpty() || format == RenderFormat.GSON) {
            return visible(field);
        }
        RenderProjection root = children.getFirst();
        return root.visibility.computeIfAbsent(field, candidate -> included(candidate, children));
    }

    public boolean included(Field field, List<RenderProjection> children) {
        RenderMember member = field.member();
        if (!children.isEmpty()) {
            List<TypeDeclaration<?>> classes = new ArrayList<>();
            for (RenderProjection child : children) {
                classes.add(child.owner);
            }
            classes.add(owner);
            member = member.inherited(classes);
        }
        return switch (format.codec()) {
            case TEXT -> text(field, member, children);
            case JACKSON -> jackson(field, member, children);
            case GSON -> !(field.annotations() instanceof FieldDeclaration declaration && declaration.isTransient());
        };
    }

    public boolean includesParent() {
        if (text.generated()) {
            return text.callSuper();
        }
        if (text.methods().isEmpty()) {
            return true;
        }
        if (parentText == null) {
            RenderMember parent = RenderMember.parentText(owner);
            parentText = text.methods().stream().anyMatch(method -> probe.projects(method, parent));
        }
        return parentText;
    }

    public boolean text(Field field, RenderMember member, List<RenderProjection> children) {
        for (RenderProjection child : children) {
            if (child.text.methods().stream().anyMatch(method -> probe.projects(method, member))) {
                return true;
            }
            if (!child.includesParent()) {
                return false;
            }
        }
        for (MethodDeclaration method : text.methods()) {
            if (probe.projects(method, member)) {
                return true;
            }
        }
        if (!text.contains(field)) {
            return false;
        }
        if (field.component() || !text.useGetters()) {
            return true;
        }
        Optional<MethodDeclaration> getter = getter(field, children);
        return getter.isEmpty() || probe.projects(getter.get(), member);
    }

    public Optional<MethodDeclaration> getter(Field field, List<RenderProjection> children) {
        for (RenderProjection child : children) {
            Optional<MethodDeclaration> getter = child.getter(field);
            if (getter.isPresent()) {
                return getter;
            }
        }
        return getter(field);
    }

    public Optional<MethodDeclaration> getter(Field field) {
        return getter(owner, field);
    }

    public static Optional<MethodDeclaration> getter(TypeDeclaration<?> owner, Field field) {
        String name = field.member().name();
        String accessor = field.component() ? name : "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        return DeclaredMembers.of(owner).methods(accessor).stream()
                .filter(method -> method.getParameters().isEmpty() && !method.isStatic()).findFirst();
    }

    public boolean jackson(Field field, RenderMember member, List<RenderProjection> children) {
        for (RenderProjection child : children) {
            if (child.json.hasSingleValue()) {
                return child.json.singleValueUses(member);
            }
        }
        if (json.hasSingleValue()) {
            return json.singleValueUses(member);
        }
        if (json.computed(member) || children.stream().anyMatch(child -> child.json.computed(member))) {
            return true;
        }
        if (json.excludes(field) || children.stream().anyMatch(child -> child.json.excludes(field))) {
            return false;
        }
        return json.field(field, member, getter(field, children));
    }

    public static boolean option(NodeWithAnnotations<?> target, String name, String key, boolean fallback) {
        return Annotations.find(target, name).stream()
                .flatMap(annotation -> AnnotationValues.expressions(annotation, Set.of(key)).stream())
                .map(ConstantValues::condition).flatMap(Optional::stream).findFirst().orElse(fallback);
    }
}
