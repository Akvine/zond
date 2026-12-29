package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.convert.ConversionException;
import org.springframework.util.unit.DataSize;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.binding.BinderCall;
import ru.akvine.zond.rules.support.binding.BindingPath;

import java.beans.Introspector;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Period;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Связывает ключ с компонентом record, параметром конструктора или свойством JavaBean. */
public final class SpringBinding {
    private static final Set<String> COLLECTIONS = Set.of("List", "Collection", "Set", "ArrayList", "LinkedList");
    private static final Set<String> MAPS = Set.of("Map", "HashMap", "LinkedHashMap", "SortedMap", "TreeMap",
            "ConcurrentMap", "ConcurrentHashMap", "NavigableMap");
    private final Map<String, List<Binding>> roots = new HashMap<>();
    private final Modules modules;
    private final BindingPath paths = new BindingPath(this);
    private final ProjectClasses classes;

    @FunctionalInterface
    public interface PropertyCheck {
        public Optional<Problem> check(ConfigProperty property, String path);
    }

    public record Binding(Optional<Path> module, boolean rootValue, PropertyCheck consumer) {
    }

    public record Selection(String path, List<Binding> bindings) {
    }

    public record Property(String name, Type type) {
    }

    public record Problem(boolean unknownKey, String message) {
    }

    public SpringBinding(List<SourceFile> sources) {
        modules = Modules.of(sources);
        classes = ProjectClasses.of(sources);
        for (SourceFile source : sources) {
            Optional<Path> module = modules.moduleOf(source.path());
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                BinderCall.read(call, classes).ifPresent(reader -> register(reader.prefix(), module, true,
                        (property, path) -> paths.check(property, reader.target(), path, "Binder")));
            }
            for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
                if (annotation.getName().getIdentifier().equals("ConfigurationProperties")
                        && AnnotationOrigin.matches(annotation, "org.springframework.boot.context.properties")) {
                    register(annotation, module);
                }
            }
        }
    }

    public void register(AnnotationExpr annotation) {
        register(annotation, Modules.fileOf(annotation).flatMap(modules::moduleOf));
    }

    public void register(AnnotationExpr annotation, Optional<Path> module) {
        for (String prefix : AnnotationValues.keys(annotation, Set.of("value", "prefix"), classes)) {
            if (prefix.isBlank() || prefix.startsWith("<")) {
                continue;
            }
            if (annotation.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner) {
                register(prefix, module, false, (property, path) -> paths.check(property, owner, path));
            } else if (annotation.getParentNode().orElse(null) instanceof MethodDeclaration factory) {
                BinderCall.Target target = BinderCall.Target.value(factory.getType());
                register(prefix, module, true, (property, path) -> paths.check(property, target, path, "@ConfigurationProperties"));
            }
        }
    }

    public void register(String prefix, Optional<Path> module, boolean rootValue, PropertyCheck consumer) {
        // Несколько потребителей одного префикса могут объявлять разные подмножества ключей.
        roots.computeIfAbsent(ConfigKeys.normalize(prefix), key -> new ArrayList<>())
                .add(new Binding(module, rootValue, consumer));
    }

    public boolean hasPrefix(String key) {
        return hasPrefix(key, Optional.empty());
    }

    public boolean hasPrefix(String key, Optional<Path> module) {
        return selection(key, module).isPresent();
    }

    public Optional<Problem> check(ConfigProperty property, String key) {
        return check(property, key, Optional.empty());
    }

    public Optional<Problem> check(ConfigProperty property, String key, Optional<Path> module) {
        return selection(key, module).flatMap(match -> checkBindings(property, match, module));
    }

    /** У префикса Binder следом может идти индекс, точка или конец ключа. */
    public Optional<Selection> selection(String key, Optional<Path> module) {
        if (roots.isEmpty()) {
            return Optional.empty();
        }
        for (int end = key.length(); end > 0; end--) {
            boolean dotted = end < key.length() && key.charAt(end) == '.';
            if (!dotted && end < key.length() && key.charAt(end) != '[') {
                continue;
            }
            List<Binding> options = roots.get(key.substring(0, end));
            if (options == null) {
                continue;
            }
            List<Binding> matches = options.stream().filter(binding -> dotted || binding.rootValue())
                    .filter(binding -> modules.sameApplication(module, binding.module())).toList();
            if (!matches.isEmpty()) {
                return Optional.of(new Selection(key.substring(dotted ? end + 1 : end), matches));
            }
        }
        return Optional.empty();
    }

    public Optional<Problem> checkBindings(ConfigProperty property, Selection selection, Optional<Path> module) {
        List<Binding> bindings = selection.bindings();
        boolean local = module.isPresent() && bindings.stream().anyMatch(binding -> binding.module().equals(module));
        boolean accepted = false;
        Problem unknown = null;
        for (Binding binding : bindings) {
            if (local && binding.module().isPresent() && !binding.module().equals(module)) {
                continue;
            }
            Optional<Problem> problem = binding.consumer().check(property, selection.path());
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
        return paths.check(property, owner, String.join(".", path));
    }

    public Optional<Type> mapValue(Type type) {
        return typeArgument(type, MAPS, 1);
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
        } else if (owner.isClassOrInterfaceDeclaration()) {
            owner.getFields().stream().filter(field -> !field.isStatic())
                    .flatMap(field -> field.getVariables().stream())
                    .forEach(v -> add(properties, v.getNameAsString(), v.getType()));
            for (MethodDeclaration method : owner.getMethods()) {
                String name = method.getNameAsString();
                if (name.startsWith("set") && name.length() > 3 && !method.isStatic()
                        && method.getParameters().size() == 1) {
                    add(properties, Introspector.decapitalize(name.substring(3)), method.getParameter(0).getType());
                } else if (name.startsWith("get") && name.length() > 3 && method.isPublic()
                        && !method.isStatic() && method.getParameters().isEmpty() && !method.getType().isVoidType()) {
                    String field = Introspector.decapitalize(name.substring(3));
                    properties.putIfAbsent(ConfigKeys.normalize(field), new Property(field, method.getType()));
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

    public Optional<Problem> checkElements(ConfigProperty property, Type element) {
        return checkElements(property, element, "@ConfigurationProperties");
    }

    public Optional<Problem> checkElements(ConfigProperty property, Type element, String origin) {
        String text = property.value();
        if (text == null || text.isBlank() || text.contains("{") || LocalTypes.typeName(element).equals("String")) {
            return Optional.empty();
        }
        int start = 0;
        while (start < text.length()) {
            int comma = text.indexOf(',', start);
            int end = comma < 0 ? text.length() : comma;
            ConfigProperty item = new ConfigProperty(property.key(), text.substring(start, end).trim(), property.line());
            Optional<Problem> problem = checkValue(item, element, origin);
            if (problem.isPresent()) {
                return problem;
            }
            start = end + 1;
        }
        return Optional.empty();
    }

    public Optional<Problem> checkValue(ConfigProperty property, Type type) {
        return checkValue(property, type, "@ConfigurationProperties");
    }

    public Optional<Problem> checkValue(ConfigProperty property, Type type, String origin) {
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
                    + property.key() + "' в " + name + " для " + origin + "."));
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
