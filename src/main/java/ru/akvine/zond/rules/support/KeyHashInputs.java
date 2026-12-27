package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;

import java.beans.Introspector;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Операции, способные изменить хеш ключа. Для собственных классов учитываем состав hashCode. */
public record KeyHashInputs(Set<String> fields, Set<String> mutators, List<Component> components) {
    public record Component(String name, Set<String> mutators, boolean hasAccessor, Optional<Expression> argument) {
    }

    private static final Set<String> LOMBOK = Set.of("Data", "EqualsAndHashCode", "Value");
    private static final Set<String> SEQUENCES = Set.of("List", "ArrayList", "LinkedList", "Vector", "Stack",
            "Set", "HashSet", "LinkedHashSet", "TreeSet", "SortedSet", "EnumSet", "CopyOnWriteArrayList",
            "CopyOnWriteArraySet", "ConcurrentSkipListSet", "NavigableSet", "SequencedSet", "BitSet");
    private static final Set<String> SEQUENCE_WRITES = Set.of("add", "addAll", "addFirst", "addLast", "remove",
            "removeAll", "removeIf", "removeFirst", "removeLast", "retainAll", "clear", "set", "removeRange",
            "replaceAll", "sort", "push", "pop", "poll", "pollFirst", "pollLast", "offer", "offerFirst",
            "offerLast", "flip", "and", "or", "xor", "andNot");
    private static final Set<String> MAP_WRITES = Set.of("put", "putAll", "putIfAbsent", "putFirst", "putLast",
            "remove", "clear", "replace", "replaceAll", "compute", "computeIfAbsent", "computeIfPresent",
            "merge", "pollFirstEntry", "pollLastEntry");
    private static final Set<String> DATE_WRITES = Set.of("setTime", "setYear", "setMonth", "setDate",
            "setHours", "setMinutes", "setSeconds");
    private static final Set<String> CONCURRENT = Set.of("ConcurrentMap", "ConcurrentHashMap", "ConcurrentSkipListMap",
            "ConcurrentSkipListSet", "CopyOnWriteArrayList", "CopyOnWriteArraySet");
    private static final Set<String> MAPS = Set.of("Map", "HashMap", "LinkedHashMap", "WeakHashMap", "EnumMap",
            "ConcurrentMap", "ConcurrentHashMap", "TreeMap", "SortedMap", "Hashtable", "NavigableMap",
            "ConcurrentSkipListMap", "SequencedMap");
    private static final Set<String> SETS = Set.of("Set", "HashSet", "LinkedHashSet", "TreeSet", "SortedSet",
            "ConcurrentSkipListSet", "NavigableSet", "SequencedSet");

    public KeyHashInputs {
        components = List.copyOf(components);
        fields = Set.copyOf(fields);
        mutators = Set.copyOf(mutators);
    }

    public static boolean container(Expression receiver, boolean map) {
        String name = LocalTypes.typeOf(receiver).orElse("");
        return (map ? MAPS : SETS).contains(name) && utilityType(receiver, name)
                && LocalTypes.findInitializer(receiver).map(Nodes::unwrap)
                .filter(Expression::isObjectCreationExpr)
                .map(value -> value.asObjectCreationExpr().getType().getNameAsString())
                .filter("IdentityHashMap"::equals).isEmpty();
    }

    public static Optional<KeyHashInputs> of(Expression key, ProjectClasses classes) {
        String name = LocalTypes.typeOf(key).orElse("");
        Set<String> writes = mutators(name);
        if (!writes.isEmpty() && utilityType(key, name)) {
            return Optional.of(new KeyHashInputs(Set.of(), writes, List.of()));
        }
        Optional<ClassOrInterfaceType> type = key instanceof ObjectCreationExpr constructor
                ? Optional.of(constructor.getType()) : LibraryTypes.declared(key).flatMap(Type::toClassOrInterfaceType);
        TypeDeclaration<?> declaration = type.flatMap(classes::resolveType).orElse(null);
        if (declaration instanceof RecordDeclaration record) {
            return recordComponents(record, key, classes);
        }
        if (declaration instanceof ClassOrInterfaceDeclaration model) {
            Set<String> fields = hashFields(model);
            if (!fields.isEmpty()) {
                return Optional.of(new KeyHashInputs(fields, Set.of(), List.of()));
            }
        }
        return Optional.empty();
    }

    private static Set<String> mutators(String name) {
        if (SEQUENCES.contains(name)) {
            return SEQUENCE_WRITES;
        }
        if (MAPS.contains(name)) {
            return MAP_WRITES;
        }
        return name.equals("Date") ? DATE_WRITES : Set.of();
    }

    private static Optional<KeyHashInputs> recordComponents(
            RecordDeclaration record, Expression key, ProjectClasses classes) {
        if (record.getParameters().isEmpty() || !record.getMethodsByName("hashCode").isEmpty()
                || !record.getCompactConstructors().isEmpty() || !record.getConstructors().isEmpty()) {
            return Optional.empty();
        }
        Expression instance = key instanceof ObjectCreationExpr ? key : LocalTypes.stableLocal(key)
                .flatMap(variable -> variable.getInitializer()).map(Nodes::unwrap).orElse(null);
        List<Component> components = new ArrayList<>();
        for (int i = 0; i < record.getParameters().size(); i++) {
            Parameter field = record.getParameter(i);
            if (!(field.getType() instanceof ClassOrInterfaceType type)) {
                continue;
            }
            String name = type.getNameAsString();
            Set<String> writes = mutators(name);
            if (writes.isEmpty() || classes.resolveType(type).isPresent()
                    || !LibraryTypes.isType(type, qualifiedName(name))) {
                continue;
            }
            Optional<Expression> argument = Optional.empty();
            if (instance instanceof ObjectCreationExpr creation
                    && creation.getArguments().size() == record.getParameters().size()
                    && classes.resolveType(creation.getType()).orElse(null) == record) {
                argument = Optional.of(Nodes.unwrap(creation.getArgument(i)));
                if (argument.get() instanceof MethodCallExpr call
                        && Evidence.named(call, "copyOf", "of", "emptyList", "emptyMap", "emptySet")) {
                    continue;
                }
            }
            String accessor = field.getNameAsString();
            components.add(new Component(accessor, writes, record.getMethodsByName(accessor).isEmpty(), argument));
        }
        return components.isEmpty() ? Optional.empty()
                : Optional.of(new KeyHashInputs(Set.of(), Set.of(), components));
    }

    public boolean writes(MethodCallExpr call) {
        String method = call.getNameAsString();
        if (mutators.contains(method)) {
            return true;
        }
        if (fields.isEmpty() || call.getArguments().size() != 1 || !method.startsWith("set") || method.length() < 4) {
            return false;
        }
        return fields.contains(Introspector.decapitalize(method.substring(3)));
    }

    private static boolean utilityType(Expression receiver, String name) {
        return LibraryTypes.compatible(receiver, name, qualifiedName(name));
    }

    private static String qualifiedName(String name) {
        return (CONCURRENT.contains(name) ? "java.util.concurrent." : "java.util.") + name;
    }

    public static Set<String> hashFields(ClassOrInterfaceDeclaration type) {
        for (MethodDeclaration method : type.getMethodsByName("hashCode")) {
            if (method.getParameters().isEmpty() && !method.isStatic()) {
                return explicitFields(method, type);
            }
        }
        if (Annotations.hasAny(type, LOMBOK)) {
            return LombokEntityMethods.includedFields(type, LombokEntityMethods.EQUALITY);
        }
        return Set.of();
    }

    private static Set<String> explicitFields(MethodDeclaration method, ClassOrInterfaceDeclaration type) {
        Set<String> names = new HashSet<>();
        method.findAll(NameExpr.class).stream().filter(name -> !LocalTypes.isLocal(name, name.getNameAsString()))
                .map(NameExpr::getNameAsString).forEach(names::add);
        method.findAll(FieldAccessExpr.class).stream().filter(field -> field.getScope().isThisExpr())
                .map(FieldAccessExpr::getNameAsString).forEach(names::add);
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (!call.getArguments().isEmpty() || call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
                continue;
            }
            String name = call.getNameAsString();
            if (name.startsWith("get") || name.startsWith("is")) {
                names.add(Introspector.decapitalize(name.substring(name.startsWith("get") ? 3 : 2)));
            }
        }
        names.removeIf(name -> type.getFieldByName(name).isEmpty());
        return names;
    }
}
