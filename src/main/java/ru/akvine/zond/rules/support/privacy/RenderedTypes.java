package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProtectedProperties;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Origin;
import ru.akvine.zond.rules.support.privacy.RenderProjection.Field;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.SAFE;
import static ru.akvine.zond.rules.support.privacy.PrivateValue.UNKNOWN;

/** Локальный кеш строится только для типов, реально попавших в вывод. Циклы DTO не раскрываются повторно. */
public final class RenderedTypes implements DiagnosticFlow.ObjectRendering {
    public record Published(Field field, PrivateValue value) {
    }

    private static final Set<String> FLAGS = Set.of("boolean", "Boolean", "Class", "void");
    private static final int MAX_DEPTH = 8;
    private static final int MAX_TYPES = 64;
    private final ProtectedProperties properties;
    private final DiagnosticFlow probe;
    private final DiagnosticPaths paths;
    private final DiagnosticBindings bindings;
    private final Map<Type, RenderShape> simpleShapes = new IdentityHashMap<>();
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
        return summary(RenderShapes.of(expression), format);
    }

    @Override
    public Optional<PrivateValue> current(Expression receiver, Construction construction, String property,
                                           RenderObservation observation, LocalMutations mutations) {
        return new InstanceValues(this, paths, observation)
                .current(receiver, construction, property, observation.format(), mutations);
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
        if (value.disclosed() && properties.isProtected(field.member().owner(), name)) {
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
            RenderShape nested = shape(field.type(), Map.of());
            if (nested != RenderShape.UNKNOWN && summary(nested, RenderFormat.TEXT).safe()) {
                continue;
            }
            result.add(new Published(field, value));
        }
        return result;
    }

    public RenderShape shape(Type type, Map<String, RenderShape> bindings) {
        if (!bindings.isEmpty()) {
            return RenderShapes.of(type, bindings);
        }
        return simpleShapes.computeIfAbsent(type, field -> RenderShapes.of(field, Map.of()));
    }

    public PrivateValue summary(TypeDeclaration<?> owner, RenderFormat format) {
        return summary(RenderShape.model(owner), format);
    }

    public PrivateValue summary(RenderShape type, RenderFormat format) {
        if (type == RenderShape.UNKNOWN) {
            return UNKNOWN;
        }
        if (type.declaration() != null && type.arguments().isEmpty()) {
            return summaries.get(format).computeIfAbsent(type.declaration(),
                    ignored -> new Walk().describe(type, format, 0, true));
        }
        return new Walk().describe(type, format, 0, true);
    }

    public record Active(RenderShape type, RenderFormat format) {
    }

    public final class Walk {
        private final List<Active> active = new ArrayList<>();
        private int remaining = MAX_TYPES;

        public PrivateValue describe(RenderShape type, RenderFormat format, int depth, boolean expandArray) {
            if (depth > MAX_DEPTH || remaining-- <= 0) {
                return UNKNOWN;
            }
            return switch (type.kind()) {
                case UNKNOWN -> UNKNOWN;
                case MODEL -> model(type, format, depth, List.of());
                case ARRAY -> format == RenderFormat.TEXT && !expandArray ? SAFE
                        : describe(type.argument(0), format, depth + 1, true);
                case ELEMENTS -> describe(type.argument(0), format, depth + 1, false);
                case OPTIONAL -> format == RenderFormat.GSON ? UNKNOWN
                        : describe(type.argument(0), format, depth + 1, false);
                case MAP -> map(type, format, depth);
            };
        }

        public PrivateValue map(RenderShape type, RenderFormat format, int depth) {
            // Ключ объекта записывается строкой. Пустая модель скалярного ключа не отменяет
            // сведения о том, какие поля значения исключил сериализатор.
            PrivateValue key = describe(type.argument(0), RenderFormat.TEXT, depth + 1, false);
            PrivateValue value = describe(type.argument(1), format, depth + 1, false);
            if (!key.disclosed() && !value.disclosed() && (key.safe() || value.safe())) {
                return SAFE;
            }
            return key.or(value);
        }

        public PrivateValue model(RenderShape type, RenderFormat format, int depth, List<RenderProjection> overrides) {
            TypeDeclaration<?> owner = type.declaration();
            if (!(owner instanceof ClassOrInterfaceDeclaration || owner instanceof RecordDeclaration)
                    || depth > MAX_DEPTH || remaining <= 0) {
                return UNKNOWN;
            }
            for (Active entry : active) {
                if (entry.format() == format && entry.type().same(type)) {
                    return SAFE;
                }
            }
            active.add(new Active(type, format));
            try {
                return members(type, format, depth, overrides);
            } finally {
                active.removeLast();
            }
        }

        public PrivateValue members(RenderShape type, RenderFormat format, int depth, List<RenderProjection> overrides) {
            TypeDeclaration<?> owner = type.declaration();
            RenderProjection projection = projection(owner, format);
            Map<String, RenderShape> bindings = type.bindings();
            PrivateValue result = SAFE;
            for (Field field : projection.fields()) {
                if (!projection.visible(field, overrides)) {
                    continue;
                }
                PrivateValue tagged = tagged(field);
                if (tagged.safe()) {
                    continue;
                }
                RenderShape nested = shape(field.type(), bindings);
                if (nested != RenderShape.UNKNOWN) {
                    PrivateValue rendered = describe(nested, format, depth + 1, projection.expandsArray(field));
                    if (rendered.disclosed() || rendered.safe()) {
                        result = result.or(memberStep(rendered, field, format));
                        continue;
                    }
                }
                if (tagged.disclosed()) {
                    result = result.or(memberStep(tagged, field, format));
                }
            }
            if (owner instanceof ClassOrInterfaceDeclaration child && !child.getExtendedTypes().isEmpty()) {
                List<RenderProjection> inherited = new ArrayList<>(overrides);
                inherited.add(projection);
                for (Type parent : child.getExtendedTypes()) {
                    RenderShape base = shape(parent, bindings);
                    if (base.declaration() != null && remaining-- > 0) {
                        result = result.or(model(base, format, depth + 1, inherited));
                    }
                }
            }
            return result;
        }
    }
}
