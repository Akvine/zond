package ru.akvine.zond.rules.resources;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.BeanScopes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Types;
import ru.akvine.zond.rules.support.memory.AspectMethodKeys;
import ru.akvine.zond.rules.support.memory.CollectionBounds;
import ru.akvine.zond.rules.support.memory.ReferenceOrigins;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Самодельный кеш: карта в поле объекта, который живет все время работы приложения. В нее добавляют записи
 * по ключам из данных, но никогда не удаляют - она растет, пока не закончится память.
 */
@Component
public class UnboundedMapCacheRule extends AbstractRule implements ProjectRule {
    private static final Set<String> MAP_TYPES = Set.of("Map", "ConcurrentMap", "HashMap", "ConcurrentHashMap",
            "LinkedHashMap", "TreeMap", "Hashtable", "ConcurrentSkipListMap", "SortedMap", "NavigableMap");
    // WeakHashMap и карты с вытеснением чистят себя сами: растущими считаются только обычные
    private static final Set<String> PLAIN_MAPS = Set.of(
            "HashMap", "ConcurrentHashMap", "LinkedHashMap", "TreeMap", "Hashtable", "ConcurrentSkipListMap");

    private static final Set<String> GROW_METHODS = Set.of("put", "putIfAbsent", "computeIfAbsent", "compute", "merge");
    private static final Set<String> SHRINK_METHODS = Set.of(
            "remove", "clear", "removeIf", "retainAll", "pollFirstEntry", "pollLastEntry", "removeAll");

    // Ключей такого типа конечное число: карта не вырастет больше него
    private static final Set<String> BOUNDED_KEYS = Set.of(
            "Boolean", "Class", "DayOfWeek", "Month", "Locale", "HttpStatus", "HttpMethod", "TimeUnit", "ChronoUnit",
            "Level", "Charset", "ZoneId");
    private static final Pattern ENUM_LIKE_KEY = Pattern.compile(".*(Type|Kind|Status|State|Mode|Level|Enum|Category)$");
    private static final Pattern CONSTANT_NAME = Pattern.compile("^[A-Z][A-Z0-9_]*$");

    // Методы, которые наполняют реестр обработчиков либо читают справочник из файла: набор ключей там задан заранее
    private static final Pattern REGISTRATION = Pattern.compile(
            "^(register|unregister|init|configure|setup|subscribe|fill|populate"
                    + "|add\\w*(Handler|Listener|Strategy|Processor|Provider|Converter|Factory|Resolver|Validator|Executor))\\w*");

    @Override
    public String code() {
        return RuleCodes.UNBOUNDED_MAP_CACHE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет карты в бинах-одиночках и статических полях, в которые только добавляют записи";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        StartupRegistrations registrations = new StartupRegistrations(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (!type.isInterface()) {
                    check(sourceFile, type, classes, registrations, violations);
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.RESOURCE;
    }

    private void check(SourceFile sourceFile, ClassOrInterfaceDeclaration type, ProjectClasses classes,
                       StartupRegistrations registrations, List<Violation> violations) {
        boolean singleton = BeanScopes.isSingletonBean(type);
        for (FieldDeclaration field : type.getFields()) {
            // Карта в обычном объекте исчезает вместе с ним; чужой код до закрытого поля не дотянется,
            // а открытое могут чистить снаружи
            if (!(field.isStatic() || singleton) || !field.isPrivate()) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                if (!MAP_TYPES.contains(LocalTypes.typeName(variable.getType())) || hasBoundedKey(variable.getType(), classes)) {
                    continue;
                }
                String name = variable.getNameAsString();
                if (!isPlainMap(variable, type)) {
                    continue;
                }
                growthOf(type, variable, registrations).ifPresent(growth -> violations.add(violation(sourceFile, variable,
                        "В карту '" + name + "' " + (field.isStatic() ? "(статическое поле)" : "бина-одиночки")
                                + " записи только добавляют ('" + growth.getNameAsString() + "' в методе '"
                                + methodName(growth) + "'). Если число разных ключей не ограничено, память может закончиться."
                                + " Ограничьте размер кеша или удаляйте устаревшие записи.")));
            }
        }
    }

    // Работа с коллекцией-значением не меняет число ключей карты.
    private static final Set<String> VIEWS = Set.of("entrySet", "keySet", "values", "subMap", "headMap",
            "tailMap", "descendingMap", "navigableKeySet", "descendingKeySet", "reversed", "iterator");

    private boolean isPlainMap(VariableDeclarator variable, ClassOrInterfaceDeclaration type) {
        List<Expression> values = new ArrayList<>();
        variable.getInitializer().ifPresent(values::add);
        type.getConstructors().forEach(constructor -> constructor.findAll(AssignExpr.class).stream()
                .filter(assignment -> isField(assignment.getTarget(), variable))
                .forEach(assignment -> values.add(assignment.getValue())));
        return !values.isEmpty() && values.stream().map(Nodes::unwrap).allMatch(this::plain);
    }

    private boolean plain(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("synchronizedMap")
                && call.getArguments().size() == 1 && LibrarySymbols.qualified(call, "java.util.Collections")) {
            value = LocalTypes.initialExpression(call.getArgument(0));
        }
        if (!(value instanceof ObjectCreationExpr creation) || creation.getAnonymousClassBody().isPresent()) {
            return false;
        }
        String name = creation.getType().getNameAsString();
        String packageName = name.startsWith("Concurrent") ? "java.util.concurrent." : "java.util.";
        return PLAIN_MAPS.contains(name) && LibraryTypes.compatible(creation, name, packageName + name);
    }

    private boolean hasBoundedKey(Type type, ProjectClasses classes) {
        Type key = LibraryTypes.argument(type, 0).orElse(null);
        if (key == null || !key.isClassOrInterfaceType()) {
            return false;
        }
        Optional<TypeDeclaration<?>> source = classes.resolveType(key.asClassOrInterfaceType());
        if (source.isPresent()) {
            return source.get().isEnumDeclaration();
        }
        String name = LocalTypes.typeName(key);
        if (BOUNDED_KEYS.contains(name)) {
            return true;
        }
        return Types.resolve(key).filter(resolved -> resolved.isReferenceType())
                .map(resolved -> resolved.asReferenceType().getTypeDeclaration()
                        .filter(declaration -> declaration.isEnum()).isPresent())
                .orElseGet(() -> ENUM_LIKE_KEY.matcher(name).matches());
    }

    private Optional<MethodCallExpr> growthOf(ClassOrInterfaceDeclaration type, VariableDeclarator variable,
                                               StartupRegistrations registrations) {
        if (type.getMethods().stream().flatMap(method -> method.findAll(AssignExpr.class).stream())
                .anyMatch(assignment -> isField(assignment.getTarget(), variable))
                || type.findFirst(ReturnStmt.class, statement -> statement.getExpression()
                .filter(value -> isField(value, variable)).isPresent()).isPresent()
                || type.findFirst(MethodReferenceExpr.class,
                method -> ReferenceOrigins.identity(method.getScope()) == variable).isPresent()) {
            return Optional.empty();
        }
        MethodCallExpr append = null;
        for (MethodCallExpr call : type.findAll(MethodCallExpr.class)) {
            if (call.getArguments().stream().anyMatch(value -> isField(value, variable))) {
                return Optional.empty();
            }
            String name = call.getNameAsString();
            if (SHRINK_METHODS.contains(name) && call.getScope().filter(scope -> view(scope, variable)).isPresent()) {
                return Optional.empty();
            }
            if (append == null && GROW_METHODS.contains(name) && !call.getArguments().isEmpty()
                    && call.getScope().filter(scope -> isField(scope, variable)).isPresent()
                    && !hasConstantKey(call) && !AspectMethodKeys.fixed(type, call.getArgument(0))
                    && !CollectionBounds.limits(call, variable)
                    && !REGISTRATION.matcher(methodName(call)).matches() && !registrations.onlyAtStartup(call)) {
                append = call;
            }
        }
        return Optional.ofNullable(append);
    }

    private boolean hasConstantKey(MethodCallExpr call) {
        Expression key = LocalTypes.initialExpression(call.getArgument(0));
        if (key.isLiteralExpr() || key.isClassExpr() || ConstantValues.evaluate(key).isPresent()) {
            return true;
        }
        if (LocalTypes.findDeclaration(key).orElse(null) instanceof VariableDeclarator variable) {
            return variable.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isFinal()
                    && (field.isStatic() || field.findAncestor(ClassOrInterfaceDeclaration.class)
                    .filter(BeanScopes::isSingletonBean).isPresent());
        }
        return key.isFieldAccessExpr() && CONSTANT_NAME.matcher(key.asFieldAccessExpr().getNameAsString()).matches()
                || key.isNameExpr() && LocalTypes.findDeclaration(key).isEmpty()
                && CONSTANT_NAME.matcher(key.asNameExpr().getNameAsString()).matches();
    }

    private boolean view(Expression value, VariableDeclarator field) {
        Expression current = value;
        while (current instanceof MethodCallExpr call && VIEWS.contains(call.getNameAsString())
                && call.getScope().isPresent()) {
            current = Nodes.unwrap(call.getScope().get());
        }
        return isField(current, field);
    }

    private boolean isField(Expression expression, VariableDeclarator field) {
        Expression value = Nodes.unwrap(expression);
        return (value.isNameExpr() || value.isFieldAccessExpr()) && LocalTypes.aliasRoot(value).orElse(null) == field;
    }

    private String methodName(Node node) {
        return node.findAncestor(MethodDeclaration.class).map(MethodDeclaration::getNameAsString).orElse("");
    }
}
