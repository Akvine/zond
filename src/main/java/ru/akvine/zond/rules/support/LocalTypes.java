package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithExtends;
import com.github.javaparser.ast.nodeTypes.NodeWithImplements;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.Type;
import lombok.experimental.UtilityClass;

import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.TypeImports;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Типы выражений. Сначала быстрый путь - то, что видно из объявлений в этом же файле (локальные переменные,
 * параметры, поля) и из литералов; если так тип не определить, спрашиваем решатель типов ({@link Types}).
 */
@UtilityClass
public class LocalTypes {
    private static final DataKey<Map<String, List<Node>>> DECLARATIONS = new DataKey<>() {
    };
    private static final ThreadLocal<Map<Expression, Optional<String>>> INFERENCE =
            ThreadLocal.withInitial(IdentityHashMap::new);
    private static final int MAX_INFERRED_EXPRESSIONS = 32;

    /**
     * Выражение, для которого известен тип места назначения: инициализатор, правая часть присваивания, return
     */
    public record TypedExpression(String targetType, Expression expression) {
    }

    /**
     * @return простое имя типа выражения (String, int, BigDecimal) либо пусто, если тип определить не удалось
     */
    public Optional<String> typeOf(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        return declaredTypeOf(value)
                .or(() -> Types.simpleName(value))
                .or(() -> Lombok.typeName(value))
                .or(() -> Types.writtenTypeName(value))
                .or(() -> inferredType(value));
    }

    // Учитываем вложенные вызовы и арифметику даже в фрагментах без решателя.
    // В редактируемом файле инициализатор локальной переменной может ссылаться на себя.
    public Optional<String> inferredType(Expression value) {
        if (!value.isMethodCallExpr() && !value.isBinaryExpr() && !value.isUnaryExpr()
                && !(value instanceof FieldAccessExpr field && field.getNameAsString().equals("length"))) {
            return Optional.empty();
        }
        Map<Expression, Optional<String>> inferred = INFERENCE.get();
        Optional<String> known = inferred.get(value);
        if (known != null) {
            return known;
        }
        if (inferred.size() >= MAX_INFERRED_EXPRESSIONS) {
            return Optional.empty();
        }
        boolean root = inferred.isEmpty();
        inferred.put(value, Optional.empty());
        try {
            Optional<String> type = value.isMethodCallExpr() ? JavaApiTypes.resultType(value.asMethodCallExpr())
                    : NumericTypes.resultType(value);
            inferred.put(value, type);
            return type;
        } finally {
            // Повторные обращения к одному инициализатору внутри выражения используют общий
            // результат. После вычисления на потоке не остаётся ссылок на узлы дерева.
            if (root) {
                inferred.clear();
            }
        }
    }

    /**
     * Является ли объект одним из перечисленных библиотечных типов (Lock, ExecutorService) либо их наследником.
     *
     * @param byName запасная проверка по имени объекта - на случай, когда тип определить не удалось
     */
    public boolean isAnyOf(Expression expression, Set<String> typeNames, Supplier<Boolean> byName) {
        Expression value = Nodes.unwrap(expression);
        Optional<String> type = typeOf(value);
        if (type.filter(typeNames::contains).isPresent()) {
            return true;
        }
        // Тип назван иначе, но может оказаться наследником: class OrderLock extends ReentrantLock
        return Types.isKindOf(value, typeNames).orElseGet(() -> type.isEmpty() && byName.get());
    }

    // Тип по литералу или объявлению в этом же файле
    private Optional<String> declaredTypeOf(Expression value) {
        if (value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()) {
            return Optional.of("String");
        }
        if (value.isBooleanLiteralExpr() || value.isInstanceOfExpr()
                || value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT
                || value instanceof BinaryExpr binary && booleanOperator(binary.getOperator())) {
            return Optional.of("boolean");
        }
        if (value.isCharLiteralExpr()) {
            return Optional.of("char");
        }
        if (value.isIntegerLiteralExpr()) {
            return Optional.of("int");
        }
        if (value.isLongLiteralExpr()) {
            return Optional.of("long");
        }
        if (value.isDoubleLiteralExpr()) {
            boolean isFloat = value.asDoubleLiteralExpr().getValue().toLowerCase().endsWith("f");
            return Optional.of(isFloat ? "float" : "double");
        }
        if (value.isObjectCreationExpr()) {
            return Optional.of(value.asObjectCreationExpr().getType().getNameAsString());
        }
        if (value.isCastExpr()) {
            return Optional.of(typeName(value.asCastExpr().getType()));
        }
        if (value.isNameExpr()) {
            return lookup(value, value.asNameExpr().getNameAsString(), true, true).flatMap(LocalTypes::declaredType);
        }
        if (value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isThisExpr()) {
            return findDeclaration(value).flatMap(LocalTypes::declaredType);
        }
        return Optional.empty();
    }

    /**
     * @return объявление переменной с таким именем: локальная переменная или параметр текущего метода, иначе поле
     */
    public Optional<Node> findDeclaration(Node usage, String name) {
        return lookup(usage, name, true);
    }

    public Optional<Node> nearest(Node usage, List<Node> candidates) {
        Node nearest = null;
        Node nearestScope = null;
        for (Node candidate : candidates) {
            if (!(candidate instanceof Parameter) && candidate.getBegin().isPresent() && usage.getBegin().isPresent()
                    && candidate.getBegin().get().isAfter(usage.getBegin().get())) {
                continue;
            }
            Node scope = scopeOf(candidate).orElse(null);
            if (scope == null) {
                continue;
            }
            boolean visible = candidate instanceof TypePatternExpr pattern
                    ? PatternScopes.visible(pattern, usage) : visibleIn(scope, usage);
            if (visible && (nearestScope == null || depth(scope) > depth(nearestScope))) {
                nearest = candidate;
                nearestScope = scope;
            }
        }
        return Optional.ofNullable(nearest);
    }

    /**
     * Параметры и локальные переменные метода по именам. Собираются один раз на метод и хранятся в самом узле:
     * искать объявление приходится на каждом имени, и обход метода ради каждого поиска на больших проектах
     * занимал большую часть времени сканирования
     */
    private Map<String, List<Node>> declarationsOf(Node callable) {
        // Правила работают в несколько потоков, а данные узла - обычная таблица без синхронизации
        synchronized (callable) {
            if (callable.containsData(DECLARATIONS)) {
                return callable.getData(DECLARATIONS);
            }
            Map<String, List<Node>> byName = new HashMap<>();
            // Имена принадлежат конкретному методу. Вложенные методы имеют собственные таблицы.
            callable.walk(node -> {
                if (node instanceof Parameter parameter && Nodes.localBindingScope(node).orElse(null) == callable) {
                    byName.computeIfAbsent(parameter.getNameAsString(), key -> new ArrayList<>()).add(node);
                } else if (node instanceof VariableDeclarator variable
                        && !(node.getParentNode().orElse(null) instanceof FieldDeclaration)
                        && Nodes.localBindingScope(node).orElse(null) == callable) {
                    byName.computeIfAbsent(variable.getNameAsString(), key -> new ArrayList<>()).add(node);
                } else if (node instanceof TypePatternExpr pattern && Nodes.localBindingScope(node).orElse(null) == callable) {
                    byName.computeIfAbsent(pattern.getNameAsString(), key -> new ArrayList<>()).add(node);
                }
            });
            callable.setData(DECLARATIONS, byName);
            return byName;
        }
    }

    public boolean visibleIn(Node scope, Node usage) {
        if (scope instanceof ForEachStmt loop) {
            return Nodes.isInside(usage, loop.getBody());
        }
        if (scope instanceof TryStmt guarded) {
            return Nodes.isInside(usage, guarded.getTryBlock())
                    || guarded.getResources().stream().anyMatch(resource -> Nodes.isInside(usage, resource));
        }
        return Nodes.isInside(usage, scope);
    }

    // Параметр виден в своем методе или лямбде, локальная переменная - в блоке, цикле или try, где объявлена
    private Optional<Node> scopeOf(Node declaration) {
        if (declaration instanceof Parameter || declaration instanceof TypePatternExpr) {
            return declaration.getParentNode();
        }
        return declaration.getParentNode()
                .flatMap(Node::getParentNode)
                .flatMap(holder -> holder instanceof ExpressionStmt ? holder.getParentNode() : Optional.of(holder));
    }

    private int depth(Node node) {
        int depth = 0;
        for (Node current = node; current.getParentNode().isPresent(); current = current.getParentNode().get()) {
            depth++;
        }
        return depth;
    }

    /**
     * @return true, если имя объявлено в самом методе - параметром или локальной переменной, а не полем класса
     */
    public boolean isLocal(Node usage, String name) {
        return findDeclaration(usage, name)
                .filter(declaration -> !(declaration instanceof EnumConstantDeclaration))
                .filter(declaration -> declaration.getParentNode()
                        .filter(owner -> owner instanceof FieldDeclaration || owner instanceof RecordDeclaration).isEmpty())
                .isPresent();
    }

    /**
     * @return объявление переменной, на которую ссылается выражение: x либо this.x
     */
    public Optional<Node> findDeclaration(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isNameExpr()) {
            return findDeclaration(value, value.asNameExpr().getNameAsString());
        }
        if (value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isThisExpr()) {
            return lookup(value, value.asFieldAccessExpr().getNameAsString(), false);
        }
        return Optional.empty();
    }

    /**
     * @return выражение, которым инициализирована переменная: для List<X> list = new LinkedList<>() это new LinkedList<>()
     */
    public Optional<Expression> findInitializer(Expression expression) {
        return findDeclaration(expression)
                .filter(declaration -> declaration instanceof VariableDeclarator)
                .flatMap(declaration -> ((VariableDeclarator) declaration).getInitializer());
    }

    /**
     * @return поле с таким именем в классе, где находится узел, либо во внешних классах
     */
    public Optional<VariableDeclarator> findField(Node from, String name) {
        return lookup(from, name, false).filter(VariableDeclarator.class::isInstance)
                .map(VariableDeclarator.class::cast);
    }

    // Внутренний метод может захватывать параметры фабрики. Сначала проверяем его
    // собственные имена, потом поля внутреннего класса, затем внешние области.
    private Optional<Node> lookup(Node from, String name, boolean includeLocals) {
        return lookup(from, name, includeLocals, false);
    }

    /** Подсказка для неполного кода может помочь найти тип, но не должна становиться источником значения. */
    public Optional<Node> lookup(Node from, String name, boolean includeLocals, boolean typeHint) {
        String qualifier = null;
        List<Node> fallback = List.of();
        if (from instanceof FieldAccessExpr access && access.getScope().isThisExpr()) {
            qualifier = access.getScope().asThisExpr().getTypeName().map(type -> type.getIdentifier()).orElse(null);
        }
        Node child = from;
        for (Node owner = from.getParentNode().orElse(null); owner != null;
                child = owner, owner = owner.getParentNode().orElse(null)) {
            if (includeLocals && (owner instanceof MethodDeclaration || owner instanceof ConstructorDeclaration
                    || owner instanceof InitializerDeclaration || owner instanceof FieldDeclaration
                    || owner instanceof CompactConstructorDeclaration || owner instanceof EnumConstantDeclaration)) {
                List<Node> candidates = declarationsOf(owner).get(name);
                if (candidates != null) {
                    Optional<Node> local = nearest(from, candidates);
                    if (local.isPresent()) {
                        return local;
                    }
                    if (typeHint && fallback.isEmpty() && !(owner instanceof FieldDeclaration)) {
                        fallback = candidates;
                    }
                }
            } else if (owner instanceof TypeDeclaration<?> type) {
                if (qualifier != null && !qualifier.equals(type.getNameAsString())) {
                    continue;
                }
                if (type instanceof RecordDeclaration record) {
                    for (Parameter component : record.getParameters()) {
                        if (component.getNameAsString().equals(name)) {
                            return Optional.of(component);
                        }
                    }
                }
                DeclaredMembers members = DeclaredMembers.of(type);
                if (type.isEnumDeclaration()) {
                    EnumConstantDeclaration constant = members.constant(name).orElse(null);
                    if (constant != null) {
                        return Optional.of(constant);
                    }
                }
                Optional<VariableDeclarator> field = members.field(name);
                if (field.isEmpty()) {
                    field = inheritedField(type, name);
                }
                if (field.isPresent() || qualifier != null) {
                    return field.map(variable -> variable);
                }
            } else if (qualifier == null && child instanceof BodyDeclaration<?>
                    && owner instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isPresent()) {
                // Аргументы конструктора вычисляются снаружи, члены анонимного класса видны только в его теле.
                Optional<VariableDeclarator> field = memberField(creation.getAnonymousClassBody().get(), name);
                if (field.isPresent()) {
                    return field.map(variable -> variable);
                }
            }
        }
        // Для неполных фрагментов сохраняем подсказку о типе только при отсутствии
        // видимого объявления. Чужой параметр из соседнего callback сюда не попадёт.
        if (!fallback.isEmpty() && fallback.stream().noneMatch(TypePatternExpr.class::isInstance)) {
            if (from instanceof NameExpr reference) {
                Optional<VariableDeclarator> imported = ConstantDeclarations.externalField(reference);
                if (imported.isPresent()) {
                    return imported.map(variable -> variable);
                }
            }
            Set<Optional<String>> types = fallback.stream().map(LocalTypes::declaredType).collect(Collectors.toSet());
            if (types.size() == 1) {
                return Optional.of(fallback.getFirst());
            }
        }
        return Optional.empty();
    }

    /** Два разных унаследованных поля одного имени могут сделать обращение неоднозначным. */
    public Optional<VariableDeclarator> inheritedField(TypeDeclaration<?> owner, String name) {
        if (!(owner instanceof NodeWithExtends<?> base && !base.getExtendedTypes().isEmpty())
                && !(owner instanceof NodeWithImplements<?> contracts && !contracts.getImplementedTypes().isEmpty())) {
            return Optional.empty();
        }
        ProjectDeclarations project = ProjectDeclarations.of(owner);
        TypeDeclaration<?> selected = null;
        VariableDeclarator match = null;
        for (TypeDeclaration<?> parent : project.ancestors(owner)) {
            VariableDeclarator candidate = DeclaredMembers.of(parent).field(name).orElse(null);
            if (candidate == null || !(candidate.getParentNode().orElse(null) instanceof FieldDeclaration field)) {
                continue;
            }
            if (selected != null) {
                if (project.ancestors(selected).stream().anyMatch(ancestor -> ancestor == parent)) {
                    continue;
                }
                return Optional.empty();
            }
            boolean contract = parent.isClassOrInterfaceDeclaration() && parent.asClassOrInterfaceDeclaration().isInterface();
            if (field.isPrivate() || !(contract || field.isPublic() || field.isProtected() || samePackage(owner, parent))) {
                return Optional.empty();
            }
            selected = parent;
            match = candidate;
        }
        return Optional.ofNullable(match);
    }

    private boolean samePackage(Node left, Node right) {
        return left.findCompilationUnit().map(TypeImports::of).map(TypeImports::packageName)
                .equals(right.findCompilationUnit().map(TypeImports::of).map(TypeImports::packageName));
    }

    public Optional<VariableDeclarator> memberField(Iterable<BodyDeclaration<?>> members, String name) {
        for (BodyDeclaration<?> member : members) {
            if (member instanceof FieldDeclaration field) {
                for (VariableDeclarator variable : field.getVariables()) {
                    if (variable.getNameAsString().equals(name)) {
                        return Optional.of(variable);
                    }
                }
            }
        }
        return Optional.empty();
    }

    public static boolean booleanOperator(BinaryExpr.Operator operator) {
        return switch (operator) {
            case AND, OR, EQUALS, NOT_EQUALS, LESS, LESS_EQUALS, GREATER, GREATER_EQUALS -> true;
            default -> false;
        };
    }

    public Optional<VariableDeclarator> stableLocal(Expression value) {
        return LocalTypes.findDeclaration(value).filter(VariableDeclarator.class::isInstance)
                .map(VariableDeclarator.class::cast)
                .filter(variable -> variable.getParentNode().filter(VariableDeclarationExpr.class::isInstance).isPresent())
                .filter(variable -> !ConstantValues.isReassigned(variable));
    }

    /** До непосредственного чтения изменяемый массив или список не передавался другому коду. */
    public static boolean isolatedInitializer(Expression initial, Expression usage) {
        return isolatedInitializer(initial, usage, usage);
    }

    /** Для ленивого потока данные могут измениться между созданием представления и collect. */
    public static boolean isolatedInitializer(Expression initial, Expression usage, Expression observation) {
        Expression read = Nodes.unwrap(usage);
        if (read == initial || Nodes.isInside(initial, read)) {
            return true;
        }
        VariableDeclarator local = stableLocal(read).orElse(null);
        if (local == null || !Nodes.isInside(initial, local)) {
            return false;
        }
        Node scope = Nodes.localBindingScope(local).orElse(null);
        if (scope == null) {
            return false;
        }
        Statement boundary = Nodes.enclosingLoop(observation).isEmpty() && !Nodes.isInNestedScope(observation, scope)
                ? observation.findAncestor(Statement.class).orElse(null) : null;
        return scope.findFirst(NameExpr.class, name -> name != read
                && name.getNameAsString().equals(local.getNameAsString())
                && (boundary == null || !Evidence.before(boundary, name))
                && findDeclaration(name).orElse(null) == local).isEmpty();
    }

    /** Первое выражение, стоящее за цепочкой неизменяемых локальных ссылок. Не заходит в поля. */
    public static Expression initialExpression(Expression source) {
        Expression current = Nodes.unwrap(source);
        for (int step = 0; step < 8; step++) {
            Expression initial = stableLocal(current).flatMap(VariableDeclarator::getInitializer).orElse(null);
            if (initial == null) {
                break;
            }
            current = Nodes.unwrap(initial);
        }
        return current;
    }

    /** Следует только по локальным ссылкам без переприсваиваний. Вызов метода может вернуть копию. */
    public Optional<Node> aliasRoot(Expression value) {
        return findDeclaration(aliasReference(value));
    }

    /** Сохраняет точку чтения исходной переменной, чтобы можно было отличить её значение до и после записи. */
    public Expression aliasReference(Expression value) {
        Expression current = Nodes.unwrap(value);
        for (int step = 0; step < 8; step++) {
            Expression initial = stableLocal(current)
                    .flatMap(VariableDeclarator::getInitializer).map(Nodes::unwrap).orElse(null);
            if (initial == null || !initial.isNameExpr()
                    && !(initial.isFieldAccessExpr() && initial.asFieldAccessExpr().getScope().isThisExpr())) {
                break;
            }
            current = initial;
        }
        return current;
    }

    public Optional<String> declaredType(Node declaration) {
        if (declaration instanceof EnumConstantDeclaration entry
                && entry.getParentNode().orElse(null) instanceof TypeDeclaration<?> type) {
            return Optional.of(type.getNameAsString());
        }
        if (declaration instanceof TypePatternExpr pattern) {
            return Optional.of(typeName(pattern.getType()));
        }
        if (declaration instanceof Parameter parameter) {
            // У параметра лямбды типа в коде нет: order -> order.isPaid(). Он виден по коллекции, которую перебирают
            return parameter.getType().isUnknownType()
                    ? ElementTypes.of(parameter).map(LocalTypes::typeName)
                    : Optional.of(typeName(parameter.getType()));
        }
        if (declaration instanceof VariableDeclarator variable) {
            // var x = new Foo() -> Foo; так же и val из Lombok. for (var item : items) - по коллекции
            if (variable.getType().isVarType() || Lombok.isVal(variable.getType())) {
                return variable.getInitializer()
                        .filter(initializer -> !initializer.isNameExpr())
                        .flatMap(LocalTypes::typeOf)
                        .or(() -> ElementTypes.of(variable).map(LocalTypes::typeName));
            }
            return Optional.of(typeName(variable.getType()));
        }
        return Optional.empty();
    }

    // java.util.Map<String, String> -> Map
    public String typeName(Type type) {
        return type.isClassOrInterfaceType() ? type.asClassOrInterfaceType().getNameAsString() : type.asString();
    }

    public List<TypedExpression> findTypedExpressions(Node root) {
        return findTypedExpressions(root, expression -> true);
    }

    /**
     * То же, но тип места назначения ищется только для выражений, которые прошли быструю проверку: решатель
     * дорог, а в таблице из тысяч присваиваний GBKFreq[54][125] = 493 нужное выражение - одно-два
     *
     * @param worthTyping нужно ли выражение правилу (например, есть ли в нем деление)
     */
    public List<TypedExpression> findTypedExpressions(Node root, Predicate<Expression> worthTyping) {
        List<TypedExpression> expressions = new ArrayList<>();

        for (VariableDeclarator variable : root.findAll(VariableDeclarator.class)) {
            variable.getInitializer().filter(worthTyping).ifPresent(initializer -> declaredType(variable)
                    .ifPresent(type -> expressions.add(new TypedExpression(type, initializer))));
        }

        for (AssignExpr assign : root.findAll(AssignExpr.class)) {
            if (assign.getOperator() == AssignExpr.Operator.ASSIGN && worthTyping.test(assign.getValue())) {
                typeOf(assign.getTarget())
                        .ifPresent(type -> expressions.add(new TypedExpression(type, assign.getValue())));
            }
        }

        for (ReturnStmt returnStmt : root.findAll(ReturnStmt.class)) {
            Optional<Node> callable = Nodes.enclosingCallable(returnStmt);
            if (returnStmt.getExpression().filter(worthTyping).isPresent()
                    && callable.isPresent()
                    && callable.get() instanceof MethodDeclaration method
                    && !Nodes.isInNestedScope(returnStmt, method)) {
                expressions.add(new TypedExpression(typeName(method.getType()), returnStmt.getExpression().get()));
            }
        }
        return expressions;
    }
}
