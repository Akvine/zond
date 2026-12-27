package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.testing.JUnitChecks.Kind;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

/** Проверяются только статически заданные поставщики. Расширения могут добавлять собственные аргументы. */
public final class JUnitArguments {
    private static final Set<String> METADATA = Set.of("ParameterizedTest", "DisplayName", "Tag", "Tags",
            "Order", "Timeout", "EnabledOnOs", "DisabledOnOs", "DisplayNameGeneration", "SuppressWarnings",
            "EnabledIf", "DisabledIf", "Deprecated", "Execution", "ResourceLock");
    private static final Set<String> NO_EMPTY = Set.of("Boolean", "Character", "Integer", "Short", "Byte",
            "Long", "Float", "Double", "BigInteger", "BigDecimal", "UUID", "Instant", "LocalDate", "LocalTime",
            "LocalDateTime", "Duration", "Object", "StringBuilder", "StringBuffer", "Optional", "OptionalInt",
            "OptionalLong", "OptionalDouble", "Class", "Number", "Enum", "CharSequence");
    private static final Set<String> NEW_EMPTY = Set.of("Collection", "SortedSet", "NavigableSet",
            "SortedMap", "NavigableMap", "ArrayList", "LinkedList", "LinkedHashSet", "TreeSet",
            "HashSet", "HashMap", "TreeMap", "LinkedHashMap");
    private static final Set<String> FACTORY = Set.of("MethodSource");
    private static final Set<String> VALUES = Set.of("ValueSource");
    private static final Set<String> VALUE = Set.of("value");
    private static final Set<String> CONVERTERS = Set.of("ConvertWith", "AggregateWith");

    private JUnitArguments() {
    }

    public static void inspect(JUnitSettings settings, TypeDeclaration<?> owner, MethodDeclaration method,
                               Set<String> annotations, BiConsumer<Kind, String> report) {
        if (METADATA.containsAll(annotations)) {
            report.accept(Kind.SOURCE, "Задайте @ValueSource, @MethodSource или другой источник аргументов.");
            return;
        }
        if (annotations.contains("MethodSource")) {
            for (AnnotationExpr source : providers(method)) {
                if (invalidProvider(settings, owner, method, source)) {
                    report.accept(Kind.FACTORY, "Проверьте имя фабрики аргументов, тип результата, сигнатуру и static. "
                            + "Для локальной фабрики без static укажите @TestInstance(PER_CLASS).");
                    break;
                }
            }
        }
        if (annotations.contains("ValueSource") && Annotations.findEffective(method, VALUES)
                .filter(annotation -> JUnitEngine.of(annotation) != JUnitEngine.OTHER)
                .filter(annotation -> values(annotation) != 1).isPresent()) {
            report.accept(Kind.VALUES, "В @ValueSource укажите ровно один непустой массив значений.");
        }
        if (method.getParameters().isEmpty()) {
            return;
        }
        Parameter first = method.getParameter(0);
        if (first.isVarArgs() || Annotations.hasAny(first, CONVERTERS)) {
            return;
        }
        Type type = first.getType();
        if (annotations.contains("EmptySource") || annotations.contains("NullAndEmptySource")) {
            String name = LocalTypes.typeName(type);
            if (type.isPrimitiveType() || NO_EMPTY.contains(name) || settings.legacyProviders() && NEW_EMPTY.contains(name)) {
                report.accept(Kind.EMPTY_VALUE, "Источник не может создать пустое значение для " + name
                        + ". Уточните тип параметра или используйте явную фабрику.");
                return;
            }
        }
        if (annotations.contains("NullSource") && type.isPrimitiveType()) {
            report.accept(Kind.NULL_VALUE, "Примитивный параметр не принимает null. Используйте класс-обёртку.");
        }
    }

    private static int values(AnnotationExpr annotation) {
        if (!annotation.isNormalAnnotationExpr()) {
            return 0;
        }
        int count = 0;
        for (MemberValuePair pair : annotation.asNormalAnnotationExpr().getPairs()) {
            Expression value = pair.getValue();
            if (!value.isArrayInitializerExpr() || !value.asArrayInitializerExpr().getValues().isEmpty()) {
                count++;
            }
        }
        return count;
    }

    private static List<AnnotationExpr> providers(MethodDeclaration method) {
        List<AnnotationExpr> providers = new ArrayList<>();
        for (AnnotationExpr source : method.getAnnotations()) {
            if (FACTORY.contains(source.getName().getIdentifier())) {
                providers.add(source);
            }
        }
        if (providers.isEmpty()) {
            Annotations.findCarried(method, FACTORY).ifPresent(providers::add);
        }
        return providers;
    }

    private static boolean invalidProvider(JUnitSettings settings, TypeDeclaration<?> owner,
                                           MethodDeclaration test, AnnotationExpr source) {
        if (JUnitEngine.of(source) == JUnitEngine.OTHER) {
            return false;
        }
        List<Expression> names = AnnotationValues.expressions(source, VALUE);
        if (names.isEmpty()) {
            return brokenFactory(settings, owner, test, test.getNameAsString());
        }
        for (Expression value : names) {
            Object text = ConstantValues.evaluate(value).orElse(null);
            if (text instanceof String name && brokenFactory(settings, owner, test, name.trim())) {
                return true;
            }
        }
        return false;
    }

    private static boolean brokenFactory(JUnitSettings settings, TypeDeclaration<?> owner,
                                         MethodDeclaration test, String reference) {
        int divider = reference.indexOf('#');
        ProjectDeclarations declarations = ProjectDeclarations.of(test);
        boolean external = divider >= 0;
        TypeDeclaration<?> target = external
                ? declarations.find(reference.substring(0, divider).replace('$', '.'), test).orElse(null) : owner;
        if (target == null) {
            // Класс может находиться в отдельном артефакте с общими тестовыми данными.
            return false;
        }
        String selector = reference.substring(divider + 1);
        int arguments = selector.indexOf('(');
        if (settings.legacyProviders() && arguments >= 0) {
            return true;
        }
        String name = arguments < 0 ? selector : selector.substring(0, arguments);
        if (name.isBlank()) {
            return true;
        }
        List<TypeDeclaration<?>> types = new ArrayList<>();
        types.add(target);
        types.addAll(declarations.ancestors(target));
        boolean inherited = false;
        for (TypeDeclaration<?> type : types) {
            if (type.isClassOrInterfaceDeclaration()) {
                ClassOrInterfaceDeclaration declared = type.asClassOrInterfaceDeclaration();
                inherited |= !declared.getExtendedTypes().isEmpty() || !declared.getImplementedTypes().isEmpty();
            }
            List<MethodDeclaration> candidates = DeclaredMembers.of(type).methods(name).stream()
                    .filter(candidate -> candidate != test)
                    .filter(candidate -> arguments < 0 || !selector.endsWith("()") || candidate.getParameters().isEmpty())
                    .toList();
            if (!candidates.isEmpty()) {
                boolean requiresStatic = external || !settings.shared(owner);
                return candidates.stream().allMatch(factory -> requiresStatic && !factory.isStatic()
                        || unsupported(factory.getType()));
            }
        }
        return !inherited && !Annotations.has(owner, "Nested");
    }

    private static boolean unsupported(Type type) {
        return type.isVoidType() || type.isPrimitiveType() || type.isClassOrInterfaceType()
                && (NO_EMPTY.contains(LocalTypes.typeName(type)) || LocalTypes.typeName(type).equals("String"))
                && !LocalTypes.typeName(type).equals("Object");
    }
}
