package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProtectedProperties;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Origin;
import ru.akvine.zond.rules.support.privacy.RenderProjection.Field;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.SAFE;
import static ru.akvine.zond.rules.support.privacy.PrivateValue.UNKNOWN;

/** Локальный кеш строится только для типов, реально попавших в вывод. Циклы DTO не раскрываются повторно. */
public final class RenderedTypes implements DiagnosticFlow.ObjectRendering {
    public record Published(Field field, PrivateValue value) {
    }

    private static final Set<String> FLAGS = Set.of("boolean", "Boolean", "Class", "void");
    private static final Set<String> SCALARS = Set.of("String", "CharSequence", "Integer", "Long", "Byte",
            "Double", "Float", "Character", "Boolean", "StringBuilder", "StringBuffer", "Object", "UUID");
    private static final int MAX_DEPTH = 5;
    private static final int MAX_TYPES = 64;
    private final ProtectedProperties properties;
    private final DiagnosticFlow probe;
    private final DiagnosticPaths paths;
    private final DiagnosticBindings bindings;
    private final Map<RenderFormat, Map<TypeDeclaration<?>, PrivateValue>> summaries = new EnumMap<>(RenderFormat.class);

    private final Map<RenderFormat, Map<TypeDeclaration<?>, RenderProjection>> projections = new EnumMap<>(RenderFormat.class);

    public RenderedTypes(ProtectedProperties properties) {
        this(properties, new DiagnosticPaths(List.of()));
    }

    public RenderedTypes(ProtectedProperties properties, DiagnosticPaths paths) {
        this(properties, paths, new DiagnosticBindings(List.of()));
    }

    public RenderedTypes(ProtectedProperties properties, DiagnosticPaths paths, DiagnosticBindings bindings) {
        this.properties = properties;
        this.bindings = bindings;
        this.paths = paths;
        this.probe = new DiagnosticFlow(properties);
        for (RenderFormat format : RenderFormat.values()) {
            projections.put(format, new IdentityHashMap<>());
            summaries.put(format, new IdentityHashMap<>());
        }
    }

    @Override
    public PrivateValue describe(Expression expression, RenderFormat format) {
        if (expression.isNameExpr() && LocalTypes.findDeclaration(expression).isEmpty()) {
            return UNKNOWN;
        }
        Optional<TypeDeclaration<?>> declaration = DiagnosticMethods.owner(expression);
        if (declaration.isEmpty()) {
            return UNKNOWN;
        }
        return summary(declaration.get(), format);
    }

    @Override
    public Optional<PrivateValue> current(Expression receiver, ObjectCreationExpr object, String property,
                                           RenderFormat format, LocalMutations mutations,
                                           Function<Expression, PrivateValue> evaluator) {
        return DiagnosticMethods.owner(object).flatMap(type -> new InstanceValues(this, paths, evaluator)
                .current(receiver, object, type, property, format, mutations));
    }

    public RenderProjection projection(TypeDeclaration<?> owner, RenderFormat format) {
        return projections.get(format).computeIfAbsent(owner, type -> new RenderProjection(type, format, probe));
    }

    public PrivateValue memberStep(PrivateValue value, Field field, RenderFormat format) {
        if (!value.disclosed()) {
            return value;
        }
        String contract = switch (format) {
            case TEXT -> "toString()";
            case JACKSON -> "Jackson";
            case GSON -> "Gson";
        };
        String memberName = field.member().owner().getNameAsString() + "." + field.member().name();
        return paths.through(value, field.member().declaration(), contract + " включает поле " + memberName);
    }

    public PrivateValue tagged(Field field) {
        String name = field.member().name();
        if (FLAGS.contains(LocalTypes.typeName(field.type()))) {
            return UNKNOWN;
        }
        PrivateValue value = DiagnosticLabels.key(name, Origin.MODEL);
        if (!value.disclosed()) {
            value = bindings.member(field.member().owner(), name);
        }
        if (value.disclosed() && properties.isProtected(Optional.of(field.member().owner().getNameAsString()), name)) {
            return SAFE;
        }
        return value;
    }

    /** Список для проверки самого toString. Он не включает вложенные поля под нейтральными именами. */
    public List<Published> declared(TypeDeclaration<?> owner) {
        RenderProjection projection = projection(owner, RenderFormat.TEXT);
        List<Published> result = new ArrayList<>();
        for (Field field : projection.fields()) {
            PrivateValue value = tagged(field);
            if (value.secret() == null || !projection.visible(field)) {
                continue;
            }
            Optional<TypeDeclaration<?>> nested = nested(field.type());
            if (nested.isPresent() && summary(nested.get(), RenderFormat.TEXT).safe()) {
                continue;
            }
            result.add(new Published(field, value));
        }
        return result;
    }

    public PrivateValue summary(TypeDeclaration<?> owner, RenderFormat format) {
        return summaries.get(format).computeIfAbsent(owner, type -> new Walk(format).describe(type, 0));
    }

    public static Optional<TypeDeclaration<?>> nested(Type type) {
        if (!type.isClassOrInterfaceType()) {
            return Optional.empty();
        }
        String name = type.asClassOrInterfaceType().getNameWithScope();
        if (SCALARS.contains(name)) {
            return Optional.empty();
        }
        return ProjectDeclarations.of(type).find(name, type);
    }

    public final class Walk {
        private final RenderFormat format;
        private final Set<TypeDeclaration<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());

        public Walk(RenderFormat format) {
            this.format = format;
        }

        public PrivateValue describe(TypeDeclaration<?> owner, int depth) {
            return describe(owner, depth, List.of());
        }

        public PrivateValue describe(TypeDeclaration<?> owner, int depth, List<RenderProjection> overrides) {
            if (depth > MAX_DEPTH || seen.size() >= MAX_TYPES
                    || !(owner instanceof ClassOrInterfaceDeclaration || owner instanceof RecordDeclaration)) {
                return UNKNOWN;
            }
            if (!seen.add(owner)) {
                return SAFE;
            }
            RenderProjection projection = projection(owner, format);
            PrivateValue result = SAFE;
            for (Field field : projection.fields()) {
                PrivateValue tagged = tagged(field);
                if (tagged.safe() || !projection.visible(field) || format == RenderFormat.JACKSON
                        && overrides.stream().anyMatch(child -> child.excludesInherited(field))) {
                    continue;
                }
                Optional<TypeDeclaration<?>> nested = nested(field.type());
                if (nested.isPresent()) {
                    PrivateValue rendered = describe(nested.get(), depth + 1);
                    if (rendered.disclosed() || rendered.safe()) {
                        result = result.or(memberStep(rendered, field, format));
                        continue;
                    }
                }
                if (tagged.disclosed()) {
                    result = result.or(memberStep(tagged, field, format));
                }
            }
            if (projection.includesParent() && owner instanceof ClassOrInterfaceDeclaration type) {
                List<RenderProjection> inherited = new ArrayList<>(overrides);
                inherited.add(projection);
                for (Type parent : type.getExtendedTypes()) {
                    Optional<TypeDeclaration<?>> base = nested(parent);
                    if (base.isPresent()) {
                        result = result.or(describe(base.get(), depth + 1, inherited));
                    }
                }
            }
            return result;
        }
    }
}
