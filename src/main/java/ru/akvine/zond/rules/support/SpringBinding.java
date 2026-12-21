package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.convert.ConversionException;
import org.springframework.util.unit.DataSize;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.files.ConfigKeys;

import java.beans.Introspector;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Period;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Связывает ключ с компонентом record, параметром конструктора или свойством JavaBean. */
public final class SpringBinding {
    private static final Pattern INDEX = Pattern.compile("\\[\\d+\\]$");
    private static final Set<String> COLLECTIONS = Set.of("List", "Collection", "Set", "ArrayList", "LinkedList");
    private static final Set<String> MAPS = Set.of("Map", "HashMap", "LinkedHashMap", "SortedMap", "TreeMap",
            "ConcurrentMap", "ConcurrentHashMap", "NavigableMap");
    private final Map<String, List<Binding>> roots = new HashMap<>();
    private final Modules modules;
    private final Map<TypeDeclaration<?>, Map<String, Property>> schemas = new IdentityHashMap<>();
    private final ProjectClasses classes;

    public record Binding(Optional<TypeDeclaration<?>> target, Optional<Path> module) {
    }

    public record Property(String name, Type type) {
    }

    public record Problem(boolean unknownKey, String message) {
    }

    public SpringBinding(List<SourceFile> sources) {
        modules = Modules.of(sources);
        classes = ProjectClasses.of(sources);
        for (SourceFile source : sources) {
            for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
                if (annotation.getName().getIdentifier().equals("ConfigurationProperties")
                        && AnnotationOrigin.matches(annotation, "org.springframework.boot.context.properties")) {
                    register(annotation);
                }
            }
        }
    }

    public void register(AnnotationExpr annotation) {
        for (String prefix : AnnotationValues.keys(annotation, Set.of("value", "prefix"), classes)) {
            if (prefix.isBlank() || prefix.startsWith("<")) {
                continue;
            }
            Optional<TypeDeclaration<?>> target = Optional.empty();
            if (annotation.getParentNode().orElse(null) instanceof TypeDeclaration<?> declaration) {
                target = Optional.of(declaration);
            } else if (annotation.getParentNode().orElse(null) instanceof MethodDeclaration factory) {
                target = declaration(factory.getType());
            }
            // Несколько потребителей одного префикса могут объявлять разные подмножества ключей.
            Optional<Path> module = Modules.fileOf(annotation).flatMap(modules::moduleOf);
            roots.computeIfAbsent(ConfigKeys.normalize(prefix), key -> new ArrayList<>()).add(new Binding(target, module));
        }
    }

    public boolean hasPrefix(String key) {
        for (int dot = key.lastIndexOf('.'); dot > 0; dot = key.lastIndexOf('.', dot - 1)) {
            if (roots.containsKey(key.substring(0, dot))) {
                return true;
            }
        }
        return false;
    }

    public Optional<Problem> check(ConfigProperty property, String key) {
        return check(property, key, Optional.empty());
    }

    public Optional<Problem> check(ConfigProperty property, String key, Optional<Path> module) {
        for (int dot = key.lastIndexOf('.'); dot > 0; dot = key.lastIndexOf('.', dot - 1)) {
            List<Binding> bindings = roots.get(key.substring(0, dot));
            if (bindings != null) {
                return checkBindings(property, key.substring(dot + 1).split("\\."), bindings, module);
            }
        }
        return Optional.empty();
    }

    private Optional<Problem> checkBindings(ConfigProperty property, String[] path, List<Binding> bindings,
                                             Optional<Path> module) {
        boolean local = module.isPresent() && bindings.stream().anyMatch(binding -> binding.module().equals(module));
        boolean accepted = false;
        Problem unknown = null;
        for (Binding binding : bindings) {
            if (local && binding.module().isPresent() && !binding.module().equals(module)) {
                continue;
            }
            Optional<Problem> problem = binding.target().flatMap(type -> checkPath(property, type, path));
            if (problem.isEmpty()) {
                accepted = true;
            } else if (!problem.get().unknownKey()) {
                return problem;
            } else {
                unknown = problem.get();
            }
        }
        return accepted ? Optional.empty() : Optional.ofNullable(unknown);
    }

    public Optional<Problem> checkPath(ConfigProperty property, TypeDeclaration<?> owner, String[] path) {
        for (int i = 0; i < path.length; i++) {
            Map<String, Property> properties = schemas.computeIfAbsent(owner, this::schema);
            if (properties.isEmpty()) {
                return Optional.empty();
            }
            String part = INDEX.matcher(path[i]).replaceFirst("");
            Property field = properties.get(part);
            if (field == null) {
                String names = properties.values().stream().map(Property::name).limit(6).collect(Collectors.joining(", "));
                return Optional.of(new Problem(true, "Ключ '" + property.key() + "' не связывается с "
                        + owner.getNameAsString() + " через @ConfigurationProperties. Проверьте имена свойств ("
                        + names + ")."));
            }
            Type type = typeArgument(field.type(), Set.of("Optional"), 0).orElse(field.type());
            if (!part.equals(path[i])) {
                type = element(type).orElse(null);
                if (type == null) {
                    return Optional.empty();
                }
            }
            // Сегмент между именем Map и полем объекта задаёт пользователь. Не сравниваем его с именами полей.
            Optional<Type> mapValue = typeArgument(type, MAPS, 1);
            if (mapValue.isPresent()) {
                if (++i >= path.length || path[i].contains("[") || path[i].contains("]")) {
                    return Optional.empty();
                }
                type = mapValue.get();
            }
            if (i == path.length - 1) {
                return checkValue(property, type);
            }
            // Неизвестные внешние типы имеют открытый набор ключей.
            owner = declaration(type).orElse(null);
            if (owner == null) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    public Optional<TypeDeclaration<?>> declaration(Type type) {
        if (!type.isClassOrInterfaceType()) {
            return Optional.empty();
        }
        ClassOrInterfaceType named = type.asClassOrInterfaceType();
        if (MAPS.contains(named.getNameAsString()) || COLLECTIONS.contains(named.getNameAsString())) {
            return Optional.empty();
        }
        return ProjectDeclarations.of(type).find(named.getNameWithScope(), type);
    }

    public Optional<Type> element(Type type) {
        if (type.isArrayType()) {
            return Optional.of(type.asArrayType().getComponentType());
        }
        return typeArgument(type, COLLECTIONS, 0);
    }

    public Optional<Type> typeArgument(Type type, Set<String> names, int index) {
        if (type.isClassOrInterfaceType() && names.contains(type.asClassOrInterfaceType().getNameAsString())) {
            return type.asClassOrInterfaceType().getTypeArguments().filter(args -> args.size() > index)
                    .map(args -> args.get(index));
        }
        return Optional.empty();
    }

    public Map<String, Property> schema(TypeDeclaration<?> owner) {
        Map<String, Property> properties = new LinkedHashMap<>();
        if (owner.isRecordDeclaration()) {
            owner.asRecordDeclaration().getParameters().forEach(p -> addParameter(properties, p));
        } else if (owner.isClassOrInterfaceDeclaration()
                && owner.asClassOrInterfaceDeclaration().getExtendedTypes().isEmpty()) {
            owner.getFields().stream().filter(field -> !field.isStatic())
                    .flatMap(field -> field.getVariables().stream())
                    .forEach(v -> add(properties, v.getNameAsString(), v.getType()));
            for (MethodDeclaration method : owner.getMethods()) {
                String name = method.getNameAsString();
                if (name.startsWith("set") && name.length() > 3 && !method.isStatic()
                        && method.getParameters().size() == 1) {
                    add(properties, Introspector.decapitalize(name.substring(3)), method.getParameter(0).getType());
                }
            }
            if (owner.getConstructors().size() == 1) {
                owner.getConstructors().getFirst().getParameters().forEach(p -> addParameter(properties, p));
            }
        }
        return properties;
    }

    public void addParameter(Map<String, Property> properties, Parameter parameter) {
        String name = Annotations.find(parameter, Set.of("Name"))
                .filter(a -> AnnotationOrigin.matches(a, "org.springframework.boot.context.properties.bind"))
                .flatMap(a -> AnnotationValues.keys(a, Set.of("value"), classes).stream().findFirst())
                .orElse(parameter.getNameAsString());
        add(properties, name, parameter.getType());
    }

    public void add(Map<String, Property> properties, String name, Type type) {
        properties.put(ConfigKeys.normalize(name), new Property(name, type));
    }

    public Optional<Problem> checkValue(ConfigProperty property, Type type) {
        String value = property.value();
        if (value == null || value.isBlank() || value.contains("{") || !type.isPrimitiveType()
                && !type.isClassOrInterfaceType()) {
            return Optional.empty();
        }
        String name = type.isPrimitiveType() ? type.asString() : type.asClassOrInterfaceType().getNameAsString();
        Class<?> target = switch (name) {
            case "boolean", "Boolean" -> Boolean.class;
            case "byte", "Byte" -> Byte.class;
            case "short", "Short" -> Short.class;
            case "int", "Integer" -> Integer.class;
            case "long", "Long" -> Long.class;
            case "float", "Float" -> Float.class;
            case "double", "Double" -> Double.class;
            case "Duration" -> Duration.class;
            case "Period" -> Period.class;
            case "DataSize" -> DataSize.class;
            default -> null;
        };
        if (target == null) {
            return declaration(type).filter(TypeDeclaration::isEnumDeclaration)
                    .map(TypeDeclaration::asEnumDeclaration)
                    .filter(enumeration -> enumeration.getEntries().stream().noneMatch(entry ->
                            enumName(entry.getNameAsString()).equals(enumName(value))))
                    .map(enumeration -> new Problem(false, "Свойство '" + property.key()
                            + "' не соответствует ни одной константе перечисления " + name + "."));
        }
        if (!type.isPrimitiveType() && !standardType(type.asClassOrInterfaceType(), target)) {
            return Optional.empty();
        }
        try {
            // Конвертеры только из Spring Boot, без загрузки классов проверяемого приложения.
            ApplicationConversionService.getSharedInstance().convert(value, target);
            return Optional.empty();
        } catch (ConversionException ex) {
            return Optional.of(new Problem(false, "Стандартный конвертер Spring Boot не может преобразовать свойство '"
                    + property.key() + "' в " + name + " для @ConfigurationProperties."));
        }
    }

    public boolean standardType(ClassOrInterfaceType type, Class<?> expected) {
        if (type.getScope().isPresent()) {
            return type.getNameWithScope().equals(expected.getName());
        }
        return type.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .filter(item -> !item.isAsterisk() && item.getName().getIdentifier().equals(type.getNameAsString()))
                .findFirst().map(item -> item.getNameAsString().equals(expected.getName()))
                .orElseGet(() -> declaration(type).isEmpty());
    }

    public String enumName(String value) {
        StringBuilder normalized = new StringBuilder(value.length());
        value.codePoints().filter(Character::isLetterOrDigit)
                .map(Character::toLowerCase).forEach(normalized::appendCodePoint);
        return normalized.toString();
    }
}
