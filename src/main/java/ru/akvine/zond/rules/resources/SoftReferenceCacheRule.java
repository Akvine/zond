package ru.akvine.zond.rules.resources;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.StreamChains;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.memory.ReferenceOrigins;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Политика очистки мягких ссылок зависит от JVM. Разные ключи могут очищаться в разное время. */
@Component
public class SoftReferenceCacheRule extends AbstractRule {
    private static final String SOFT_REFERENCE = "SoftReference";
    private static final String SOFT_VALUES = "softValues";
    private static final String REFERENCE_MAP = "ConcurrentReferenceHashMap";
    private static final String SPRING_MAP = "org.springframework.util." + REFERENCE_MAP;
    // Построители кешей Guava и Caffeine
    private static final Set<String> CACHE_BUILDERS = Set.of("newBuilder", "from");
    private static final Set<String> MAP_TYPES = Set.of(
            "Map", "HashMap", "ConcurrentHashMap", "ConcurrentMap", "LinkedHashMap", "TreeMap", "Hashtable",
            "WeakHashMap", "SortedMap", "NavigableMap");
    private static final String ADVICE = ". При необходимости задайте явный предел размера и срок жизни записей"
            + " в Caffeine или другом кеше";
    private static final String UNPREDICTABLE = ". Время и порядок очистки мягких ссылок не гарантированы."
            + " При нехватке памяти возможны частые промахи и повторные запросы к источнику данных";

    @Override
    public String code() {
        return RuleCodes.SOFT_REFERENCE_CACHE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет самодельные кеши на SoftReference: мягкие ссылки ключом карты, значениями"
                + " карты и в полях, softValues() и ConcurrentReferenceHashMap";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (VariableDeclarator variable : sourceFile.nodesOf(VariableDeclarator.class)) {
            if (TestClasses.isInside(variable)) {
                continue;
            }
            boolean field = variable.getParentNode().filter(parent -> parent instanceof FieldDeclaration).isPresent();
            String name = variable.getNameAsString();
            if (hasSoftKey(variable.getType())) {
                violations.add(violation(sourceFile, variable,
                        "SoftReference как ключ карты '" + name + "' наследует equals и hashCode от Object. "
                                + "Через новую ссылку на тот же объект запись не найти. Очистка значения ссылки "
                                + "сама по себе не удаляет ключ из обычной карты" + ADVICE));
            } else if (field && (isSoft(variable.getType()) || hasSoftValue(variable.getType()))) {
                violations.add(violation(sourceFile, variable,
                        "Поле '" + name + "' содержит SoftReference" + UNPREDICTABLE + ADVICE)
                        .withLevel(ErrorLevel.MINOR));
            }
        }

        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            // CacheBuilder.newBuilder().softValues(), Caffeine.newBuilder().softValues()
            boolean builder = SOFT_VALUES.equals(call.getNameAsString()) && call.getArguments().isEmpty()
                    && StreamChains.callsBefore(call).stream()
                    .anyMatch(step -> CACHE_BUILDERS.contains(step.getNameAsString())
                            && (LibrarySymbols.on(step, "com.github.benmanes.caffeine.cache.Caffeine")
                            || LibrarySymbols.on(step, "com.google.common.cache.CacheBuilder")));
            if (builder && !TestClasses.isInside(call)) {
                violations.add(violation(sourceFile, call,
                        "softValues(): значения кеша хранятся по мягким ссылкам" + UNPREDICTABLE
                                + ". Проверьте ограничения кеша maximumSize(...),"
                                + " expireAfterWrite(...)").withLevel(ErrorLevel.MINOR));
            }
        }

        for (ObjectCreationExpr creation : sourceFile.nodesOf(ObjectCreationExpr.class)) {
            // У ConcurrentReferenceHashMap ссылки мягкие, если явно не задан ReferenceType.WEAK
            boolean soft = REFERENCE_MAP.equals(creation.getType().getNameAsString())
                    && matches(creation.getType(), SPRING_MAP) && softEntries(creation);
            boolean stored = creation.findAncestor(FieldDeclaration.class).isPresent()
                    || creation.getParentNode().orElse(null) instanceof AssignExpr assignment
                    && LocalTypes.findDeclaration(assignment.getTarget()).flatMap(node -> node.getParentNode())
                    .filter(FieldDeclaration.class::isInstance).isPresent();
            if (soft && stored && !TestClasses.isInside(creation)) {
                violations.add(violation(sourceFile, creation,
                        "new ConcurrentReferenceHashMap<>() хранит записи по мягким ссылкам" + UNPREDICTABLE + ADVICE)
                        .withLevel(ErrorLevel.MINOR));
            }
        }
        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    private boolean softEntries(ObjectCreationExpr creation) {
        int arguments = creation.getArguments().size();
        if (arguments != 2 && arguments != 4) {
            return true;
        }
        Expression policy = creation.getArgument(arguments - 1);
        Expression value = ReferenceOrigins.source(policy);
        String name = LibrarySymbols.constantName(value);
        if (name.equals("WEAK") || name.equals("SOFT")) {
            return name.equals("SOFT");
        }
        if (arguments == 4 || LocalTypes.typeOf(policy).filter("ReferenceType"::equals).isPresent()) {
            return false;
        }
        return !value.isConditionalExpr() && !value.isMethodCallExpr();
    }

    private boolean matches(Type type, String owner) {
        if (!type.isClassOrInterfaceType()) {
            return false;
        }
        ClassOrInterfaceType named = type.asClassOrInterfaceType();
        if (named.getScope().isPresent()) {
            return named.getNameWithScope().equals(owner);
        }
        String name = named.getNameAsString();
        return LibraryTypes.isType(named, owner) || ProjectDeclarations.of(named).find(name, named).isEmpty()
                && LibraryTypes.parameter(named, name).isEmpty() && named.findCompilationUnit().stream()
                .flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> !item.isAsterisk() && item.getNameAsString().endsWith("." + name)
                        && !item.getNameAsString().equals(owner));
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.RESOURCE;
    }

    // Map<SoftReference<K>, V>
    private boolean hasSoftKey(Type type) {
        return typeArgument(type, 0).filter(this::isSoft).isPresent();
    }

    // Map<K, SoftReference<V>>
    private boolean hasSoftValue(Type type) {
        return typeArgument(type, 1).filter(this::isSoft).isPresent();
    }

    private boolean isSoft(Type type) {
        return SOFT_REFERENCE.equals(LocalTypes.typeName(type)) && matches(type, "java.lang.ref.SoftReference");
    }

    private Optional<Type> typeArgument(Type type, int index) {
        if (!type.isClassOrInterfaceType() || !MAP_TYPES.contains(LocalTypes.typeName(type))) {
            return Optional.empty();
        }
        ClassOrInterfaceType map = type.asClassOrInterfaceType();
        String name = map.getNameAsString();
        String owner = name.startsWith("Concurrent") ? "java.util.concurrent." + name : "java.util." + name;
        return map.getTypeArguments().filter(arguments -> arguments.size() > index).map(arguments -> arguments.get(index))
                .filter(value -> SOFT_REFERENCE.equals(LocalTypes.typeName(value)) && matches(map, owner));
    }
}
