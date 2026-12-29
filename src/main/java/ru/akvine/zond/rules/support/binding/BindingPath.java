package ru.akvine.zond.rules.support.binding;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.rules.support.SpringBinding;
import ru.akvine.zond.rules.support.SpringBinding.Problem;
import ru.akvine.zond.rules.support.SpringBinding.Property;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Индекс списка и ключ карты потребляют отдельный сегмент. Точки внутри [ключа] сохраняются. */
public final class BindingPath {
    private static final int MAX_SEGMENTS = 64;
    private static final int MAX_BASES = 16;

    private final Map<TypeDeclaration<?>, Map<String, Property>> schemas = new IdentityHashMap<>();
    private final SpringBinding binding;

    public BindingPath(SpringBinding binding) {
        this.binding = binding;
    }

    public record Segment(String name, boolean bracketed) {
        public boolean index() {
            return bracketed && !name.isEmpty() && name.chars().allMatch(Character::isDigit);
        }
    }

    /** Переменные типа разрешаются в месте объявления конкретного наследника, без правок AST. */
    public record Bound(Type type, Map<String, Bound> variables) {
        public Bound nested(Type child) {
            if (child instanceof ClassOrInterfaceType named && named.getScope().isEmpty()
                    && named.getTypeArguments().isEmpty()) {
                Bound substitution = variables.get(named.getNameAsString());
                if (substitution != null) {
                    return substitution;
                }
            }
            return new Bound(child, variables);
        }

        public Map<String, Bound> arguments(TypeDeclaration<?> owner) {
            if (!(owner instanceof NodeWithTypeParameters<?> generic) || generic.getTypeParameters().isEmpty()
                    || !(type instanceof ClassOrInterfaceType named) || named.getTypeArguments().isEmpty()) {
                return Map.of();
            }
            List<Type> arguments = named.getTypeArguments().get();
            if (arguments.size() != generic.getTypeParameters().size()) {
                return Map.of();
            }
            Map<String, Bound> result = new HashMap<>();
            for (int i = 0; i < arguments.size(); i++) {
                result.put(generic.getTypeParameter(i).getNameAsString(), nested(arguments.get(i)));
            }
            return Map.copyOf(result);
        }
    }

    public record Lookup(Bound bound, String knownFields) {
    }

    public static List<Segment> split(String path) {
        List<Segment> parts = new ArrayList<>();
        int start = 0;
        while (start < path.length()) {
            if (parts.size() >= MAX_SEGMENTS) {
                return List.of();
            }
            if (path.charAt(start) == '[') {
                int end = path.indexOf(']', start + 1);
                if (end < 0 || end == start + 1) {
                    return List.of();
                }
                parts.add(new Segment(path.substring(start + 1, end), true));
                start = end + 1;
            } else {
                int end = start;
                while (end < path.length() && path.charAt(end) != '.' && path.charAt(end) != '[') {
                    end++;
                }
                if (end == start) {
                    return List.of();
                }
                parts.add(new Segment(path.substring(start, end), false));
                start = end;
            }
            if (start < path.length() && path.charAt(start) == '.') {
                start++;
            }
        }
        return parts;
    }

    public Optional<Problem> check(ConfigProperty property, TypeDeclaration<?> owner, String path) {
        return traverse(property, split(path), 0, owner, null, "@ConfigurationProperties");
    }

    public Optional<Problem> check(ConfigProperty property, BinderCall.Target target, String path, String origin) {
        List<Segment> segments = split(path);
        if (!path.isEmpty() && segments.isEmpty()) {
            return Optional.empty();
        }
        int start = 0;
        if (target.shape() == BinderCall.Shape.ELEMENTS) {
            if (segments.isEmpty()) {
                return binding.checkElements(property, target.type(), origin);
            }
            if (!segments.getFirst().index()) {
                return Optional.empty();
            }
            start++;
        } else if (target.shape() == BinderCall.Shape.MAP_VALUES) {
            if (segments.isEmpty()) {
                return Optional.empty();
            }
            start++;
        }
        return traverse(property, segments, start, null, new Bound(target.type(), Map.of()), origin);
    }

    /** Вход с типа класса из аннотации либо с уже известного типа аргумента Binder. */
    public Optional<Problem> traverse(ConfigProperty property, List<Segment> segments, int position,
                                      TypeDeclaration<?> owner, Bound bound, String origin) {
        Map<String, Bound> variables = Map.of();
        while (position < segments.size() || bound != null) {
            if (bound == null) {
                Segment segment = segments.get(position++);
                if (segment.bracketed() || owner == null) {
                    return Optional.empty();
                }
                Lookup field = lookup(owner, variables, segment.name());
                if (field.bound() == null) {
                    if (field.knownFields().isEmpty()) {
                        return Optional.empty();
                    }
                    return Optional.of(new Problem(true, "Ключ '" + property.key() + "' не связывается с "
                            + owner.getNameAsString() + " через " + origin + ". Проверьте имена свойств ("
                            + field.knownFields() + ")."));
                }
                bound = field.bound();
            }
            Optional<Type> optional = binding.typeArgument(bound.type(), Set.of("Optional"), 0);
            if (optional.isPresent()) {
                bound = bound.nested(optional.get());
            }
            Optional<Type> element = binding.element(bound.type());
            Optional<Type> mapValue = binding.mapValue(bound.type());
            if (position == segments.size()) {
                if (element.isPresent()) {
                    return binding.checkElements(property, bound.nested(element.get()).type(), origin);
                }
                return binding.checkValue(property, bound.type(), origin);
            }
            if (mapValue.isPresent()) {
                // Карта может называться routes.eu, routes[eu] или routes[eu.west].
                position++;
                bound = bound.nested(mapValue.get());
            } else if (element.isPresent() && segments.get(position).index()) {
                position++;
                bound = bound.nested(element.get());
            } else {
                owner = binding.declaration(bound.type()).orElse(null);
                if (owner == null) {
                    return Optional.empty();
                }
                variables = bound.arguments(owner);
                bound = null;
            }
        }
        return Optional.empty();
    }

    public Lookup lookup(TypeDeclaration<?> owner, Map<String, Bound> variables, String field) {
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i < MAX_BASES; i++) {
            Map<String, Property> members = schemas.computeIfAbsent(owner, binding::schema);
            Property property = members.get(field);
            if (property != null) {
                Bound source = new Bound(property.type(), variables);
                return new Lookup(source.nested(property.type()), "");
            }
            if (names.size() < 6) {
                members.values().stream().map(Property::name).limit(6).forEach(names::add);
            }
            if (!(owner instanceof ClassOrInterfaceDeclaration type) || type.getExtendedTypes().isEmpty()) {
                return new Lookup(null, names.stream().limit(6).collect(Collectors.joining(", ")));
            }
            if (type.getExtendedTypes().size() != 1) {
                break;
            }
            Bound parent = new Bound(type.getExtendedTypes().get(0), variables);
            owner = binding.declaration(parent.type()).orElse(null);
            if (owner == null) {
                // У библиотечного родителя могут быть свои свойства, неизвестные текущему проекту.
                break;
            }
            variables = parent.arguments(owner);
        }
        return new Lookup(null, "");
    }
}
