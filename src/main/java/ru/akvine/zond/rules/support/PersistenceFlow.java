package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.beans.Introspector;
import java.util.*;
import java.util.regex.Matcher;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation.Step;

/** У каждого persistence context и каждой сущности своя идентичность, не зависящая от имени ссылки. */
public final class PersistenceFlow {
    public enum Kind {
        ENTITY,
        SESSION,
        DISCARDED_MANAGED_CHANGE,
        QUERY_BEFORE_EXPLICIT_FLUSH,
        REFRESH_BEFORE_FLUSH,
        CLEAR_BEFORE_FLUSH;

        public boolean checksPendingChanges() {
            return this == REFRESH_BEFORE_FLUSH || this == CLEAR_BEFORE_FLUSH;
        }
    }

    public enum Status {
        NEW,
        MANAGED,
        DETACHED,
        REMOVED
    }

    public record Entity(int context, String type, Status status, boolean proxy) {
        public Entity update(int owner, Status next) {
            return new Entity(owner, type, next, proxy);
        }
    }

    private static final Set<String> CONTEXTS = Set.of("EntityManager", "Session");
    private static final Set<String> OPERATIONS = Set.of(
            "find",
            "load",
            "getReference",
            "get",
            "persist",
            "remove",
            "merge",
            "refresh",
            "lock",
            "detach",
            "evict",
            "clear",
            "close",
            "flush",
            "createQuery",
            "createNativeQuery",
            "setFlushMode",
            "setHibernateFlushMode");
    private static final String[] QUERY_READS = {
            "getResultList", "getSingleResult", "getSingleResultOrNull", "getResultStream", "list", "uniqueResult"
    };
    private static final Set<String> QUERY_TERMINALS = Set.of(QUERY_READS);

    private final Review scan;
    private final Kind kind;
    private static final int DEPTH = 6;
    private static final int MAX_FORWARDING_DEPTH = 16;
    private static final int MAX_TRANSFER_STEPS = 24;
    private static final PerSources<Traversal> TRAVERSALS = new PerSources<>();

    public record Traversal(List<MethodDeclaration> roots, Set<MethodDeclaration> routes,
                            Set<MethodDeclaration> observable) {}

    public static final class Transfers {
        private final PersistenceAccessors accessors = new PersistenceAccessors();
        private final ConstructorFields constructors = new ConstructorFields(accessors);
        private final PersistenceCopies copies;

        public Transfers(CallGraph graph) {
            copies = new PersistenceCopies(accessors, graph);
        }
    }

    public static final class Budget {
        private final Traversal traversal;
        private final Transfers transfers;
        private final Map<Integer, TypeDeclaration<?>> allocatedTypes = new HashMap<>();
        int next;
        // Один и тот же параметр или внедрённый менеджер может впервые встретиться в разных ветвях.
        private final Map<Node, Map<String, Integer>> persistenceContexts = new IdentityHashMap<>();
        int calls = 64;
        int expandedDepth = 1;
        boolean transactionBound;
        Map<String, String> managerAliases = Map.of();
        final Set<Integer> injected = new HashSet<>();
        final Map<TransactionContext, Integer> sessions = new HashMap<>();
        final Set<Integer> opened = new HashSet<>();
        final Set<MethodDeclaration> stack = Collections.newSetFromMap(new IdentityHashMap<>());

        public Budget(Traversal traversal, Transfers transfers) {
            this.traversal = traversal;
            this.transfers = transfers;
        }
    }

    public record TransactionContext(int injection, int transaction) {
    }

    private record Exit(int value, PersistenceFlow state) {}

    private final Budget budget;
    private final Set<Node> reported;
    private List<Exit> exits = new ArrayList<>();
    private String receiver = "@root.";
    private int receiverId;
    private boolean transactionActive;
    private int transactionIdentity;
    private String transactionManager = "";
    private final Map<Integer, List<Step>> history = new HashMap<>();
    private final List<Step> calls = new ArrayList<>();
    private final Map<String, Integer> names = new HashMap<>();
    private final Map<Integer, Entity> entities = new HashMap<>();

    /** Кэш первого уровня общий для find и getReference только внутри одного контекста. */
    public record EntityKey(int context, String type, String id) {
    }

    private final Map<EntityKey, Integer> managed = new HashMap<>();
    private PersistenceKeys keys = new PersistenceKeys();

    private record Relation(int entity, String name) {}

    private final Map<Integer, Relation> relations = new HashMap<>();
    private final Set<Integer> contexts = new HashSet<>(), closed = new HashSet<>();
    private final Set<String> loaded = new HashSet<>();
    // Сохраняем владельца изменения даже после выхода локальной ссылки из области видимости.
    private final Map<Integer, Integer> dirty = new LinkedHashMap<>();
    private final Set<Integer> deferredFlush = new HashSet<>();

    public record Query(int context, String entity, Boolean deferred, Optional<RepositoryFetch.Plan> plan) {
    }

    private final Map<Integer, Query> queries = new HashMap<>();
    private static final java.util.regex.Pattern FROM =
            java.util.regex.Pattern.compile("(?i)\\bfrom\\s+([A-Za-z_$][\\w$]*)\\b");

    private PersistenceFlow(Review scan, Kind kind, Budget budget, Set<Node> reported) {
        this.scan = scan;
        this.kind = kind;
        this.budget = budget;
        this.reported = reported;
    }

    public static void inspect(Review scan, Kind kind) {
        boolean targeted = kind != Kind.ENTITY && kind != Kind.SESSION;
        List<MethodDeclaration> terminals = targeted ? terminals(scan, kind) : List.of();
        if (targeted && terminals.isEmpty()) {
            return;
        }
        boolean transactionBound = scan.setting("spring.jpa.open-in-view")
                .filter("false"::equalsIgnoreCase)
                .isPresent();
        // Общий индекс не зависит от настроек. При выключенном OSIV анализ сессий
        // дополнительно начинает обход с чтений через репозитории текущего приложения.
        boolean repositories = transactionBound && kind == Kind.SESSION;
        Traversal traversal = repositories
                ? traversal(scan, true)
                : TRAVERSALS.get(scan.context().sources(), ignored -> traversal(scan, false));
        if (traversal.roots.isEmpty()) {
            return;
        }
        CallGraph graph = scan.graph();
        Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        Map<String, String> managerAliases = transactionBound ? TransactionFacts.managerAliases(scan) : Map.of();
        Transfers transfers = new Transfers(graph);
        Set<MethodDeclaration> relevant = targeted ? graph.callersReaching(terminals) : Set.of();
        for (MethodDeclaration method : traversal.roots) {
            if (targeted && !relevant.contains(method)) {
                continue;
            }
            Budget budget = new Budget(traversal, transfers);
            budget.transactionBound = transactionBound;
            budget.managerAliases = managerAliases;
            budget.stack.add(method);
            PersistenceFlow root = new PersistenceFlow(scan, kind, budget, reported);
            BlockStmt body = method.getBody().orElseThrow();
            root.transactionActive = transactionBound && TransactionScopes.isInTransaction(body, graph);
            if (root.transactionActive && graph.callsTo(method).stream()
                    .allMatch(edge -> TransactionScopes.throughProxy(edge.site(), method))) {
                root.transactionManager = TransactionFacts.namedManager(method);
            }
            root.block(body);
        }
    }

    /** Только начало пути должно вести к проверяемой операции. Все помощники с побочными
     * эффектами на таком пути по-прежнему разбираются, в том числе выполняющие flush(). */
    public static List<MethodDeclaration> terminals(Review scan, Kind kind) {
        String[] names = switch (kind) {
            case CLEAR_BEFORE_FLUSH -> new String[]{"clear"};
            case REFRESH_BEFORE_FLUSH -> new String[]{"refresh"};
            case DISCARDED_MANAGED_CHANGE -> new String[]{"detach", "evict"};
            case QUERY_BEFORE_EXPLICIT_FLUSH -> QUERY_READS;
            default -> new String[0];
        };
        return scan.calls(names)
                .filter(call -> kind == Kind.QUERY_BEFORE_EXPLICIT_FLUSH || contextOperation(call))
                .map(call -> call.findAncestor(MethodDeclaration.class))
                .flatMap(Optional::stream)
                .toList();
    }

    private static Traversal traversal(Review scan, boolean repositories) {
        Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<MethodDeclaration> roots = new ArrayList<>();
        PersistenceOrigins origins = new PersistenceOrigins(scan);
        for (SourceFile source : scan.context().sources()) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (repositories && repositoryRead(call)
                        && call.getScope().flatMap(scope -> RepositoryEntities.entityOf(scope, scan.classes())).isPresent()) {
                    origins.supply(call);
                } else if (!contextOperation(call, origins)) {
                    continue;
                }
                MethodDeclaration method = call.findAncestor(MethodDeclaration.class).orElse(null);
                if (method != null && method.getBody().isPresent() && seen.add(method)) {
                    roots.add(method);
                }
            }
        }
        if (roots.isEmpty() || origins.isEmpty()) {
            return new Traversal(List.of(), Set.of(), Set.of());
        }
        CallGraph graph = scan.graph();
        List<MethodDeclaration> observable = new ArrayList<>(roots);
        List<MethodDeclaration> effects = new ArrayList<>(roots);
        scan.methods().filter(method -> createsState(method, graph, observable)).forEach(effects::add);
        Set<MethodDeclaration> routes = graph.callersReaching(effects);
        int first = 0;
        for (int d = 0; d < MAX_FORWARDING_DEPTH && first < roots.size(); d++) {
            int end = roots.size();
            for (; first < end; first++) {
                if (d >= DEPTH && !forwardsCall(roots.get(first))) {
                    continue;
                }
                for (CallGraph.Call call : graph.callsTo(roots.get(first))) {
                    if (seen.add(call.caller())) {
                        roots.add(call.caller());
                    }
                }
            }
        }
        // Вызываемые помощники могут получать контекст в аргументе. Фильтруем только точки входа.
        Set<MethodDeclaration> providers = origins.callers(graph);
        roots.removeIf(root -> !providers.contains(root));
        return new Traversal(List.copyOf(roots), routes, graph.callersReaching(observable));
    }

    /**
     * Даже без явного вызова JPA помощник может вернуть новый объект, сохранить его
     * в поле или открыть контекст. Сущности из XML могут не иметь аннотации Entity.
     */
    private static boolean createsState(MethodDeclaration method, CallGraph graph, List<MethodDeclaration> observable) {
        if (method.getBody().isEmpty()) {
            return false;
        }
        boolean allocates = CONTEXTS.contains(LocalTypes.typeName(method.getType()));
        Node.PreOrderIterator nodes = new Node.PreOrderIterator(method.getBody().get());
        boolean throwsException = false;
        boolean returns = false;
        boolean modifiesState = false;
        while (nodes.hasNext()) {
            Node node = nodes.next();
            if (node instanceof MethodCallExpr call) {
                String name = call.getNameAsString();
                if (name.equals("openSession") || name.equals("createEntityManager") || name.equals("getTransaction")) {
                    modifiesState = true;
                    allocates = true;
                }
            } else if (node instanceof VariableDeclarator variable
                    && CONTEXTS.contains(LocalTypes.typeName(variable.getType()))) {
                allocates = true;
                modifiesState = true;
            } else if (node instanceof ObjectCreationExpr object) {
                Node parent = object.getParentNode().orElse(null);
                if (parent instanceof ReturnStmt || parent instanceof AssignExpr || parent instanceof VariableDeclarator
                        || parent instanceof CastExpr || parent instanceof EnclosedExpr
                        || parent instanceof MethodCallExpr call && call.getScope().orElse(null) != object
                                && !graph.targetsOf(call).isEmpty()) {
                    allocates = true;
                }
            } else if (node instanceof AssignExpr assignment && !modifiesState) {
                modifiesState = mayStoreReference(assignment.getTarget());
            } else if (node instanceof ThrowStmt) {
                throwsException = true;
            } else if (node instanceof ReturnStmt) {
                returns = true;
            }
        }
        if (modifiesState || throwsException && !returns && interruptsFlow(method.getBody().get())) {
            observable.add(method);
        }
        return allocates || throwsException && !returns;
    }

    /**
     * У void-метода нет обязательного return. Исключение из catch или отдельной
     * ветви не исключает обычного завершения. При наличии отслеживаемой сущности
     * такой метод по-прежнему разбирается по полному набору routes.
     */
    private static boolean interruptsFlow(Statement statement) {
        if (statement instanceof BlockStmt block) {
            return block.getStatements().stream().anyMatch(PersistenceFlow::interruptsFlow);
        }
        if (statement instanceof IfStmt branch) {
            if (branch.getCondition() instanceof BooleanLiteralExpr condition) {
                return condition.getValue() ? interruptsFlow(branch.getThenStmt())
                        : branch.getElseStmt().map(PersistenceFlow::interruptsFlow).orElse(false);
            }
            return interruptsFlow(branch.getThenStmt())
                    && branch.getElseStmt().map(PersistenceFlow::interruptsFlow).orElse(false);
        }
        if (statement instanceof TryStmt attempt) {
            return attempt.getFinallyBlock().map(PersistenceFlow::interruptsFlow).orElse(false)
                    || interruptsFlow(attempt.getTryBlock());
        }
        if (statement instanceof WhileStmt loop && !loop.getCondition().isBooleanLiteralExpr()) {
            return false;
        }
        return statement.findFirst(ThrowStmt.class).isPresent();
    }

    /** Локальный счётчик или буфер примитивов не переносит сущности между вызовами. */
    private static boolean mayStoreReference(Expression target) {
        if (!target.isNameExpr() && !target.isFieldAccessExpr()) {
            return false;
        }
        Node declaration = LocalTypes.findDeclaration(target).orElse(null);
        if (declaration instanceof Parameter) {
            return false;
        }
        if (!(declaration instanceof VariableDeclarator variable)) {
            return true;
        }
        return variable.getParentNode().orElse(null) instanceof FieldDeclaration
                && !variable.getType().getElementType().isPrimitiveType();
    }

    /** Прямой делегат не создаёт веток анализа. Общий предел переходов остаётся в силе. */
    public static boolean forwardsCall(MethodDeclaration method) {
        BlockStmt body = method.getBody().orElse(null);
        if (body == null || body.getStatements().size() != 1) {
            return false;
        }
        Statement statement = body.getStatement(0);
        Expression result = statement instanceof ReturnStmt returned
                ? returned.getExpression().orElse(null)
                : statement instanceof ExpressionStmt action ? action.getExpression() : null;
        if (!(result instanceof MethodCallExpr call)
                || call.getScope().filter(scope -> !scope.isNameExpr() && !scope.isThisExpr()).isPresent()) {
            return false;
        }
        return call.getArguments().stream().allMatch(argument -> argument.isNameExpr() || argument.isLiteralExpr());
    }

    /** DTO с прямолинейным заполнением полей не разветвляет состояние пути. */
    public static boolean projection(MethodDeclaration method) {
        BlockStmt body = method.getBody().orElse(null);
        if (body == null || body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt result)) {
            return false;
        }
        Expression scope = result.getExpression().orElse(null);
        while (scope instanceof MethodCallExpr call) {
            scope = call.getScope().orElse(null);
        }
        if (!(scope instanceof ObjectCreationExpr)) {
            return false;
        }
        int remaining = 128;
        Node.PreOrderIterator nodes = new Node.PreOrderIterator(result);
        while (nodes.hasNext()) {
            Node part = nodes.next();
            if (--remaining < 0 || part instanceof ConditionalExpr || part instanceof SwitchExpr
                    || part instanceof LambdaExpr || part instanceof ObjectCreationExpr creation
                    && creation.getAnonymousClassBody().isPresent()) {
                return false;
            }
        }
        return true;
    }

    private static boolean repositoryRead(MethodCallExpr call) {
        String name = call.getNameAsString();
        return name.startsWith("findBy")
                || name.startsWith("findFirstBy")
                || name.startsWith("findTopBy")
                || Set.of("getReferenceById", "getById", "getOne").contains(name);
    }

    private int repository(MethodCallExpr call) {
        ClassOrInterfaceDeclaration repo = call.getScope()
                .flatMap(s -> RepositoryEntities.repositoryOf(s, scan.classes()))
                .orElse(null);
        if (repo == null
                || repo.getExtendedTypes().stream()
                        .noneMatch(t -> t.getNameAsString().endsWith("Repository"))) {
            return 0;
        }
        ClassOrInterfaceDeclaration type = RepositoryEntities.entityOf(repo, scan.classes())
                .filter(t -> Annotations.has(t, "Entity"))
                .orElse(null);
        if (type == null) {
            return 0;
        }
        String entity = type.getNameAsString();
        MethodDeclaration declaration = null;
        for (MethodDeclaration m : repo.getMethodsByName(call.getNameAsString())) {
            if (m.getParameters().size() != call.getArguments().size()) {
                continue;
            }
            if (declaration != null || !Set.of(entity, "Optional<" + entity + ">").contains(m.getTypeAsString())
                    || m.getBody().isPresent()) {
                return 0;
            }
            declaration = m;
        }
        Optional<Set<String>> fetched = RepositoryFetch.paths(call, scan.classes());
        if (fetched.isEmpty()) {
            return 0;
        }
        boolean active = activeAt(call);
        boolean separate = active && declaration != null && TransactionScopes.throughProxy(call, declaration)
                && (TransactionFacts.requiresNew(declaration) || differentManager(call, declaration)
                        || TransactionalAnnotations.findEffective(declaration)
                                .flatMap(TransactionalAnnotations::findOwnBehaviorPropagation)
                                .filter("NOT_SUPPORTED"::equals)
                                .isPresent());
        // Локальную переменную вне транзакции уже проверяет jr:83.
        if (!active
                && budget.stack.size() == 1
                && call.findAncestor(VariableDeclarator.class).isPresent()) {
            return 0;
        }
        int context = ++budget.next;
        budget.injected.add(context);
        int id = ++budget.next;
        entities.put(
                id,
                new Entity(
                        context,
                        entity,
                        active && !separate ? Status.MANAGED : Status.DETACHED,
                        call.getNameAsString().startsWith("get")));
        for (String name : fetched.get()) {
            loaded.add(id + "." + name);
        }
        record(id, call, "загрузка " + entity + " через " + repo.getNameAsString());
        return id;
    }

    private static boolean contextOperation(MethodCallExpr call) {
        return contextOperation(call, null);
    }

    private static boolean contextOperation(MethodCallExpr call, PersistenceOrigins origins) {
        if (!OPERATIONS.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
            return false;
        }
        int arguments = call.getArguments().size();
        if (call.getNameAsString().equals("get") && arguments < 2) {
            return false;
        }
        Optional<String> type = call.getScope().flatMap(LocalTypes::typeOf);
        if (type.isPresent() && !type.get().equals("var")) {
            if (!CONTEXTS.contains(type.get()) || !PersistenceOrigins.allowsContext(call.getScope().orElseThrow())) {
                return false;
            }
            if (origins != null) {
                origins.supply(call);
            }
            return true;
        }
        // Для неизвестного получателя отбрасываем несовместимые перегрузки
        // наподобие Lock.lock(), Matcher.find() и Map.merge(key, value, fn).
        return switch (call.getNameAsString()) {
            case "lock", "find", "load" -> arguments >= 2;
            case "merge" -> arguments == 1 || arguments == 2;
            case "clear", "close", "flush" -> arguments == 0;
            default -> arguments >= 1;
        };
    }

    private boolean returned(ReturnStmt ret) {
        int value = ret.getExpression().map(this::eval).orElse(0);
        if (budget.stack.size() > 1) {
            exits.add(new Exit(value, fork()));
        }
        return false;
    }

    private boolean block(BlockStmt block) {
        for (Statement statement : block.getStatements()) {
            if (statement.isEmptyStmt() || statement.isLocalClassDeclarationStmt()
                    || statement.isLocalRecordDeclarationStmt()) {
                continue;
            }
            if (statement instanceof ReturnStmt ret) {
                return returned(ret);
            }
            if (statement instanceof ThrowStmt) {
                return false;
            }
            if (statement instanceof ExpressionStmt e) {
                eval(e.getExpression());
            } else if (statement instanceof BlockStmt inner) {
                if (!block(inner)) {
                    return false;
                }
            } else if (statement instanceof TryStmt t && t.getCatchClauses().isEmpty()) {
                List<Integer> resources = new ArrayList<>();
                for (Expression resource : t.getResources()) {
                    resources.add(eval(resource));
                }
                int start = exits.size();
                boolean normal = block(t.getTryBlock());
                ArrayList<PersistenceFlow.Exit> pending = new ArrayList<>(exits.subList(start, exits.size()));
                exits.subList(start, exits.size()).clear();
                for (Exit exit : pending) {
                    PersistenceFlow state = exit.state;
                    state.finishResources(resources, t);
                    if (t.getFinallyBlock().isEmpty()
                            || state.block(t.getFinallyBlock().get())) {
                        exits.add(exit);
                    }
                }
                if (!normal && budget.stack.size() > 1) {
                    return false;
                }
                finishResources(resources, t);
                if (t.getFinallyBlock().isPresent()
                        && !block(t.getFinallyBlock().get())) {
                    return false;
                }
                if (!normal) {
                    return false;
                }
            } else if (statement instanceof IfStmt branch) {
                Optional<Boolean> condition = membership(branch.getCondition());
                if (condition.isPresent()) {
                    boolean continues = condition.get()
                            ? body(branch.getThenStmt()) : branch.getElseStmt().map(this::body).orElse(true);
                    if (!continues) {
                        return false;
                    }
                    continue;
                }
                eval(branch.getCondition());
                PersistenceFlow yes = fork();
                if (kind == Kind.SESSION) {
                    yes.refineLoad(branch.getCondition(), true);
                    refineLoad(branch.getCondition(), false);
                }
                boolean thenContinues = yes.body(branch.getThenStmt());
                boolean elseContinues = branch.getElseStmt().map(this::body).orElse(true);
                if (!thenContinues && !elseContinues) {
                    return false;
                }
                if (!thenContinues) {
                    continue;
                }
                if (!elseContinues) {
                    adopt(yes);
                    continue;
                }
                intersect(yes);
            } else if (Nodes.isLoop(statement)) {
                inspectLoop(statement);
            } else if (statement instanceof SynchronizedStmt synchronizedBlock) {
                if (!block(synchronizedBlock.getBody())) {
                    return false;
                }
            } else if (kind.checksPendingChanges() && statement instanceof TryStmt guarded) {
                inspectGuarded(guarded);
            } else {
                names.clear();
                entities.clear();
                closed.clear();
            }
        }
        return true;
    }

    /** Для предупреждения достаточно одного выполнимого прохода. Нулевое число итераций тоже возможно. */
    private void inspectLoop(Statement loop) {
        if (loop instanceof WhileStmt test && test.getCondition() instanceof BooleanLiteralExpr condition
                && !condition.getValue()) {
            return;
        }
        Statement body = switch (loop) {
            case ForEachStmt each -> each.getBody();
            case ForStmt counted -> counted.getBody();
            case WhileStmt repeated -> repeated.getBody();
            case DoStmt once -> once.getBody();
            default -> null;
        };
        if (body == null) {
            return;
        }
        if (loop instanceof ForStmt counter && IterationBounds.counterBound(counter) == 0
                || loop instanceof ForEachStmt each && IterationBounds.upperBound(each.getIterable(), 12) == 0) {
            return;
        }
        PersistenceFlow iteration = fork();
        if (iteration.body(body)) {
            if (loop instanceof DoStmt) {
                adopt(iteration);
            } else {
                intersect(iteration);
            }
        }
    }

    private void inspectGuarded(TryStmt attempt) {
        PersistenceFlow normal = fork();
        for (Expression resource : attempt.getResources()) {
            normal.eval(resource);
        }
        boolean continues = normal.block(attempt.getTryBlock());
        for (CatchClause handler : attempt.getCatchClauses()) {
            PersistenceFlow caught = fork();
            if (caught.block(handler.getBody())) {
                if (continues) {
                    normal.intersect(caught);
                } else {
                    normal.adopt(caught);
                    continues = true;
                }
            }
        }
        if (continues) {
            adopt(normal);
        }
        attempt.getFinallyBlock().ifPresent(this::block);
    }

    private boolean body(Statement stmt) {
        if (stmt.isEmptyStmt()) {
            return true;
        }
        if (stmt instanceof BlockStmt block) {
            return block(block);
        }
        if (stmt instanceof ReturnStmt r) {
            return returned(r);
        }
        if (stmt instanceof ThrowStmt) {
            return false;
        }
        if (stmt instanceof ExpressionStmt e) {
            eval(e.getExpression());
        } else {
            names.clear();
            entities.clear();
        }
        return true;
    }

    /** Не вычисляем условие повторно, если оно содержит вызовы с побочными эффектами. */
    public Optional<Boolean> membership(Expression condition) {
        Expression value = Nodes.unwrap(condition);
        if (value instanceof BooleanLiteralExpr literal) {
            return Optional.of(literal.getValue());
        }
        boolean negate = false;
        while (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            negate = !negate;
            value = Nodes.unwrap(unary.getExpression());
        }
        if (!(value instanceof MethodCallExpr call) || !call.getNameAsString().equals("contains")
                || call.getArguments().size() != 1 || call.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (!scope.isNameExpr() && !(scope.isFieldAccessExpr() && scope.asFieldAccessExpr().getScope().isThisExpr())) {
            return Optional.empty();
        }
        int context = currentContext(eval(scope));
        Integer id = names.get(reference(Nodes.unwrap(call.getArgument(0))));
        Entity entity = entities.get(id);
        if (!contexts.contains(context) || closed.contains(context) || entity == null
                || entity.context != context && entity.status == Status.MANAGED) {
            return Optional.empty();
        }
        return Optional.of(negate != (entity.status == Status.MANAGED));
    }

    /** Проверка состояния даёт факт только на нужной ветви. Сам getter повторно не вызываем. */
    public void refineLoad(Expression guard, boolean expected) {
        Expression value = Nodes.unwrap(guard);
        if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            refineLoad(unary.getExpression(), !expected);
            return;
        }
        if (value instanceof BinaryExpr binary && (expected && binary.getOperator() == BinaryExpr.Operator.AND
                || !expected && binary.getOperator() == BinaryExpr.Operator.OR)) {
            refineLoad(binary.getLeft(), expected);
            refineLoad(binary.getRight(), expected);
            return;
        }
        if (!expected || !(value instanceof MethodCallExpr call) || call.getArguments().isEmpty()) {
            return;
        }
        boolean hibernate = call.getNameAsString().equals("isInitialized") && call.getArguments().size() == 1
                && LibrarySymbols.on(call, "org.hibernate.Hibernate");
        boolean jpa = call.getNameAsString().equals("isLoaded") && call.getScope().filter(scope ->
                LocalTypes.typeOf(scope).filter(Set.of("PersistenceUnitUtil", "PersistenceUtil")::contains).isPresent()
                        || scope instanceof MethodCallExpr util && Evidence.named(util, "getPersistenceUnitUtil", "getPersistenceUtil"))
                .isPresent();
        if (!hibernate && !jpa) {
            return;
        }
        Expression test = Nodes.unwrap(call.getArgument(0));
        Integer owner = names.get(reference(test));
        if (jpa && call.getArguments().size() == 2 && call.getArgument(1).isStringLiteralExpr()) {
            if (entities.containsKey(owner)) {
                loaded.add(owner + "." + call.getArgument(1).asStringLiteralExpr().asString());
            }
        } else if (test instanceof MethodCallExpr getter && getter.getArguments().isEmpty()
                && getter.getScope().isPresent() && getter.getNameAsString().startsWith("get")) {
            Integer id = names.get(reference(getter.getScope().get()));
            if (entities.containsKey(id)) {
                loaded.add(id + "." + Introspector.decapitalize(getter.getNameAsString().substring(3)));
            }
        } else if (relations.containsKey(owner)) {
            Relation relation = relations.get(owner);
            loaded.add(relation.entity + "." + relation.name);
        } else if (entities.containsKey(owner)) {
            loaded.add(owner + ".*");
        }
    }

    private void finishResources(List<Integer> resources, TryStmt statement) {
        for (int id : resources) {
            if (contexts.contains(id)) {
                closed.add(id);
                record(id, statement, "закрытие ресурса try");
                detachAll(id, statement, "закрытие ресурса try");
            }
        }
    }

    private void intersect(PersistenceFlow other) {
        names.entrySet().removeIf(e -> !e.getValue().equals(other.names.get(e.getKey())));
        entities.entrySet().removeIf(e -> !e.getValue().equals(other.entities.get(e.getKey())));
        managed.entrySet().removeIf(e -> !e.getValue().equals(other.managed.get(e.getKey())));
        closed.retainAll(other.closed);
        // Гарантируем инициализацию только после загрузки на всех продолжающихся ветвях.
        loaded.retainAll(other.loaded);
        if (kind.checksPendingChanges()) {
            // Для риска потери достаточно пути, на котором синхронизации не было.
            dirty.putAll(other.dirty);
        } else {
            dirty.entrySet().retainAll(other.dirty.entrySet());
        }
        deferredFlush.retainAll(other.deferredFlush);
        queries.entrySet().removeIf(e -> !e.getValue().equals(other.queries.get(e.getKey())));
    }

    private void adopt(PersistenceFlow branch) {
        history.clear();
        history.putAll(branch.history);
        names.clear();
        names.putAll(branch.names);
        entities.clear();
        entities.putAll(branch.entities);
        managed.clear();
        managed.putAll(branch.managed);
        relations.clear();
        relations.putAll(branch.relations);
        contexts.clear();
        contexts.addAll(branch.contexts);
        closed.clear();
        closed.addAll(branch.closed);
        loaded.clear();
        loaded.addAll(branch.loaded);
        dirty.clear();
        dirty.putAll(branch.dirty);
        deferredFlush.clear();
        deferredFlush.addAll(branch.deferredFlush);
        queries.clear();
        queries.putAll(branch.queries);
    }

    private PersistenceFlow fork() {
        PersistenceFlow copy = new PersistenceFlow(scan, kind, budget, reported);
        copy.keys = keys;
        copy.transactionActive = transactionActive;
        copy.transactionIdentity = transactionIdentity;
        copy.transactionManager = transactionManager;
        copy.exits = exits;
        copy.receiver = receiver;
        copy.receiverId = receiverId;
        copy.calls.addAll(calls);
        copy.adopt(this);
        return copy;
    }

    /** Чтение ссылки без выполнения выражения, например при проверке em.contains(...). */
    private String reference(Expression value) {
        Expression expression = Nodes.unwrap(value);
        if (expression instanceof FieldAccessExpr field) {
            Expression scope = Nodes.unwrap(field.getScope());
            if (scope.isThisExpr()) {
                return receiver + field.getNameAsString();
            }
            String base = reference(scope);
            int owner = names.getOrDefault(base, 0);
            return prefix(owner, base) + field.getNameAsString();
        }
        if (expression instanceof NameExpr name) {
            if (LocalTypes.findDeclaration(expression)
                    .flatMap(Node::getParentNode)
                    .filter(parent -> parent instanceof FieldDeclaration || parent instanceof RecordDeclaration)
                    .isPresent()) {
                return receiver + name.getNameAsString();
            }
            return name.getNameAsString();
        }
        return expression.toString();
    }

    private String prefix(int owner, String base) {
        if (owner != 0) {
            return "@" + owner + ".";
        }
        return (base.startsWith("@") ? base : receiver + base) + ".";
    }

    private String fieldKey(FieldAccessExpr field, int owner) {
        if (field.getScope().isThisExpr()) {
            return receiver + field.getNameAsString();
        }
        String base = owner == 0 ? reference(field.getScope()) : "";
        return prefix(owner, base) + field.getNameAsString();
    }

    /** В Java получатель поля вычисляется ровно один раз, до правой части присваивания. */
    private int assign(AssignExpr assignment) {
        Expression target = assignment.getTarget();
        String key;
        int owner;
        String member;
        if (target instanceof FieldAccessExpr field) {
            owner = eval(field.getScope());
            member = field.getNameAsString();
            key = fieldKey(field, owner);
        } else {
            key = reference(target);
            owner = key.startsWith(receiver) ? receiverId : 0;
            member = target.asNameExpr().getNameAsString();
        }
        int value = eval(assignment.getValue());
        mutate(owner, member, assignment);
        names.put(key, value);
        return value;
    }

    private int contextIdentity(Expression expression, String name) {
        if (!kind.checksPendingChanges()) {
            return ++budget.next;
        }
        Node declaration = LocalTypes.findDeclaration(expression).orElse(expression);
        return budget.persistenceContexts.computeIfAbsent(declaration, ignored -> new HashMap<>())
                .computeIfAbsent(name, ignored -> ++budget.next);
    }

    /** Инъекция EntityManager даёт прокси. При приостановке транзакции у него меняется физический контекст. */
    public int currentContext(int owner) {
        if (transactionIdentity == 0 || !budget.injected.contains(owner)) {
            return owner;
        }
        TransactionContext key = new TransactionContext(owner, transactionIdentity);
        int session = budget.sessions.computeIfAbsent(key, ignored -> ++budget.next);
        contexts.add(session);
        budget.injected.add(session);
        return session;
    }

    private int eval(Expression expression) {
        Expression e = Nodes.unwrap(expression);
        if (e instanceof VariableDeclarationExpr declaration) {
            int id = 0;
            for (VariableDeclarator v : declaration.getVariables()) {
                id = v.getInitializer().map(this::eval).orElse(0);
                if (PersistenceOrigins.context(v.getType())) {
                    if (id == 0) {
                        id = ++budget.next;
                    }
                    contexts.add(id);
                }
                names.put(v.getNameAsString(), id);
            }
            return id;
        }
        if (e instanceof AssignExpr assignment
                && (assignment.getTarget().isNameExpr()
                        || assignment.getTarget().isFieldAccessExpr())) {
            return assign(assignment);
        }
        if (e instanceof ThisExpr self && self.getTypeName().isEmpty()) {
            return receiverId;
        }
        if (e instanceof ObjectCreationExpr object) {
            return create(object);
        }
        if (e instanceof NameExpr || e instanceof FieldAccessExpr) {
            String name = e instanceof FieldAccessExpr field
                    ? fieldKey(field, eval(field.getScope())) : reference(e);
            if (names.containsKey(name)) {
                return names.get(name);
            }
            if (LocalTypes.typeOf(e).filter(CONTEXTS::contains).isPresent() && PersistenceOrigins.allowsContext(e)) {
                int id = contextIdentity(e, name);
                names.put(name, id);
                contexts.add(id);
                if (budget.transactionBound
                        && LocalTypes.findDeclaration(e)
                                .flatMap(Node::getParentNode)
                                .filter(FieldDeclaration.class::isInstance)
                                .map(FieldDeclaration.class::cast)
                                .flatMap(f -> Annotations.find(f, "PersistenceContext"))
                                .filter(a -> !a.toString().contains("EXTENDED"))
                                .isPresent()) {
                    budget.injected.add(id);
                }
                return id;
            }
        }
        if (e instanceof BinaryExpr binary) {
            eval(binary.getLeft());
            if (binary.getOperator() != BinaryExpr.Operator.AND && binary.getOperator() != BinaryExpr.Operator.OR) {
                eval(binary.getRight());
            }
            return 0;
        }
        if (!(e instanceof MethodCallExpr call)) {
            return 0;
        }
        String method = call.getNameAsString();
        int owner = call.getScope().map(this::eval).orElse(0);
        int[] args = call.getArguments().stream().mapToInt(this::eval).toArray();
        if ((method.equals("openSession") || method.equals("createEntityManager") || method.equals("getCurrentSession"))
                && call.getScope().filter(PersistenceOrigins::factory).isPresent()) {
            contexts.add(++budget.next);
            if (!method.equals("getCurrentSession")) {
                budget.opened.add(budget.next);
            }
            record(budget.next, call, method + "()");
            return budget.next;
        }
        if (contexts.contains(owner) && OPERATIONS.contains(method)) {
            return operation(currentContext(owner), call, args);
        }
        if (call.getScope().orElse(null) instanceof MethodCallExpr get
                && get.getNameAsString().equals("getTransaction")
                && Set.of("commit", "rollback").contains(method)) {
            get.getScope().map(this::reference).map(names::get).ifPresent(this::flushed);
        }
        Query query = queries.get(owner);
        if (query != null) {
            if (QUERY_TERMINALS.contains(method)) {
                boolean deferred = query.deferred != null ? query.deferred : deferredFlush.contains(query.context);
                if (!deferred) {
                    flushed(query.context);
                } else if (kind == Kind.QUERY_BEFORE_EXPLICIT_FLUSH) {
                    for (int id : dirty.keySet()) {
                        Entity value = entities.get(id);
                        if (value != null
                                && value.status == Status.MANAGED
                                && value.context == query.context
                                && value.type.equals(query.entity)) {
                            report(
                                    id,
                                    call,
                                    "Запрос к " + value.type
                                            + " после изменения сущности при режиме COMMIT или MANUAL");
                            break;
                        }
                    }
                }
                if (query.plan.isPresent() && Set.of("getSingleResult", "getSingleResultOrNull", "uniqueResult")
                        .contains(method)) {
                    int id = ++budget.next;
                    entities.put(id, new Entity(query.context, query.entity, Status.MANAGED, false));
                    for (String field : query.plan.get().loaded()) {
                        loaded.add(id + "." + field);
                    }
                    record(id, call, "загрузка " + query.entity + " запросом JPQL");
                    return id;
                }
                return 0;
            }
            if (Set.of("setParameter", "setFirstResult", "setMaxResults").contains(method)) {
                return owner;
            }
            if (Set.of("setFlushMode", "setHibernateFlushMode").contains(method) && args.length == 1) {
                String mode = call.getArgument(0).toString();
                boolean deferred = mode.endsWith(".COMMIT") || mode.endsWith(".MANUAL");
                if (deferred || mode.endsWith(".AUTO") || mode.endsWith(".ALWAYS")) {
                    queries.put(owner, new Query(query.context, query.entity, deferred, query.plan));
                    return owner;
                }
                queries.remove(owner);
            }
        }
        if (kind == Kind.SESSION && budget.transactionBound && repositoryRead(call)) {
            int id = repository(call);
            if (id != 0) {
                return id;
            }
        }
        List<MethodDeclaration> targets = scan.graph().targetsOf(call);
        MethodDeclaration target = PersistenceOrigins.target(targets, call);
        boolean callable = target != null && !budget.stack.contains(target);
        Entity entity = entities.get(owner);
        PersistenceAccessors.Access effect = callable ? budget.transfers.accessors.find(target).orElse(null) : null;
        if (targets.isEmpty() && args.length <= 1 && !scan.graph().isLinked(call)) {
            TypeDeclaration<?> declared = budget.allocatedTypes.get(owner);
            if (declared != null) {
                effect = PersistenceAccessors.generated(declared, method, args.length).orElse(null);
            }
        }
        if (entity != null && effect == null && method.startsWith("set") && method.length() > 3 && args.length == 1) {
            mutate(owner, Introspector.decapitalize(method.substring(3)), call);
        }
        if (entity != null && effect == null && (method.equals("orElseThrow")
                || method.equals("get") && args.length == 0)) {
            return owner;
        }
        if (entity != null && args.length == 0) {
            String field = effect != null && effect.action() == PersistenceAccessors.Action.READ ? effect.field()
                    : method.startsWith("get") && method.length() > 3 ? Introspector.decapitalize(method.substring(3)) : "";
            if (!field.isEmpty()) {
                int relation = access(owner, entity, call, field);
                if (relation != 0) {
                    return relation;
                }
            }
        }
        if (relations.containsKey(owner) && !Set.of("getClass", "getId").contains(method)) {
            loadRelation(relations.get(owner), call);
            return 0;
        }
        boolean initialize = method.equals("initialize") && args.length == 1
                && LibrarySymbols.on(call, "org.hibernate.Hibernate");
        if (initialize && relations.containsKey(args[0])) {
            loadRelation(relations.get(args[0]), call);
            return 0;
        }
        if (initialize && entities.containsKey(args[0])) {
            PersistenceFlow.Entity value = entities.get(args[0]);
            if (value.status == Status.MANAGED) {
                loaded.add(args[0] + ".*");
            }
            if (kind == Kind.SESSION
                    && value.proxy
                    && value.status == Status.DETACHED
                    && !loaded.contains(args[0] + ".*")) {
                report(args[0], call, "Инициализация отсоединённого прокси без открытой сессии");
            }
            return 0;
        }
        if (method.equals("unwrap") && contexts.contains(owner)) {
            return owner;
        }
        if (effect != null) {
            return transfer(call, owner, args, effect);
        }
        if (callable) {
            if (target.getBody().get().getStatements().isEmpty() || !needsInvocation(call, target, owner, args)) {
                return 0;
            }
            if (entity == null || entity.status == Status.NEW) {
                PersistenceCopies.Copy plan = budget.transfers.copies.find(target).orElse(null);
                if (plan != null) {
                    return copyFields(call, owner, plan);
                }
            }
            if (budget.stack.size() <= MAX_FORWARDING_DEPTH && budget.calls > 0
                    && (budget.expandedDepth <= DEPTH || projection(target))) {
                return invoke(call, target, owner, args);
            }
            String reason = budget.calls <= 0 ? "число вызовов" : "глубина";
            ru.akvine.zond.models.AnalysisRun.limit(target, "Лимит переходов JPA · " + reason);
        }
        for (int id : args) {
            if (contexts.contains(id)) {
                entities.entrySet().removeIf(it -> it.getValue().context == id);
            }
        }
        return 0;
    }

    /** Получатель и аргументы уже вычислены, включая все их побочные эффекты. */
    private boolean needsInvocation(MethodCallExpr call, MethodDeclaration target, int owner, int[] args) {
        // Создание локального объекта в вычислении числа или массива байтов не означает
        // выхода сущности из метода. Сохраняем обход при записи в поле, JPA-операциях,
        // прерывании пути и наличии управляемых объектов даже у косвенного вызова.
        if ((target.getType().isVoidType() || target.getType().getElementType().isPrimitiveType())
                && !budget.traversal.observable().contains(target) && contexts.isEmpty() && queries.isEmpty()
                && relations.isEmpty() && entities.values().stream().allMatch(entity -> entity.status == Status.NEW)) {
            return false;
        }
        if (budget.traversal.routes().contains(target)) {
            return true;
        }
        for (int id : args) {
            if (id != 0) {
                return true;
            }
        }
        if (owner != 0) {
            Entity entity = entities.get(owner);
            if (entity == null || entity.status != Status.NEW) {
                return true;
            }
        }
        String scope = receiverFor(call, owner);
        for (Map.Entry<String, Integer> entry : names.entrySet()) {
            if (entry.getValue() != 0 && entry.getKey().startsWith(scope)) {
                return true;
            }
        }
        return false;
    }

    private String receiverFor(MethodCallExpr call, int owner) {
        if (call.getScope().isEmpty() || TransactionScopes.selfCall(call)) {
            return receiver;
        }
        return prefix(owner, owner == 0 ? reference(call.getScope().get()) : "");
    }

    private int create(ObjectCreationExpr creation) {
        creation.getScope().ifPresent(this::eval);
        int[] arguments = creation.getArguments().stream().mapToInt(this::eval).toArray();
        int id = ++budget.next;
        entities.put(id, new Entity(0, creation.getType().getNameAsString(), Status.NEW, false));
        record(id, creation, "создание объекта");
        if (creation.getAnonymousClassBody().isPresent()) {
            return id;
        }
        TypeDeclaration<?> type = scan.classes().resolveType(creation.getType()).orElse(null);
        if (type == null) {
            return id;
        }
        budget.allocatedTypes.put(id, type);
        if (arguments.length == 0) {
            return id;
        }
        Map<String, Integer> fields = budget.transfers.constructors.of(creation, type);
        String scope = prefix(id, "");
        fields.forEach((name, index) -> {
            if (index >= 0 && arguments[index] != 0) {
                int value = arguments[index];
                names.put(scope + name, value);
                if (traceTransfer(value)) {
                    record(value, creation, "инициализация поля " + type.getNameAsString() + "." + name);
                }
            }
        });
        return id;
    }

    private int copyFields(MethodCallExpr call, int owner, PersistenceCopies.Copy plan) {
        int copy = ++budget.next;
        entities.put(copy, new Entity(0, plan.type(), Status.NEW, false));
        String from = receiverFor(call, owner);
        String to = prefix(copy, "");
        for (PersistenceCopies.Move move : plan.moves()) {
            int stored = names.getOrDefault(from + move.source(), 0);
            names.put(to + move.destination(), stored);
            if (traceTransfer(stored)) {
                record(stored, call, "копирование поля " + move.source() + " в " + move.destination());
            }
        }
        record(copy, call, "создание копии " + plan.type());
        return copy;
    }

    // У долгой цепочки DTO ограничиваем только второстепенные шаги. Смена состояния
    // сущности и завершающая операция остаются в объяснении независимо от длины пути.
    private boolean traceTransfer(int id) {
        return id != 0 && scan.explainPaths() && history.getOrDefault(id, List.of()).size() < MAX_TRANSFER_STEPS;
    }

    private int transfer(MethodCallExpr call, int owner, int[] args, PersistenceAccessors.Access effect) {
        String scope = receiverFor(call, owner);
        int instance = owner == 0 && scope.equals(receiver) ? receiverId : owner;
        int value = switch (effect.action()) {
            case READ -> names.getOrDefault(scope + effect.field(), 0);
            case ARGUMENT -> args[0];
            case SELF -> instance;
            case EMPTY -> 0;
            case CLEAR, WRITE -> {
                int input = effect.action() == PersistenceAccessors.Action.CLEAR ? 0 : args[0];
                names.put(scope + effect.field(), input);
                mutate(instance, effect.field(), call);
                if (traceTransfer(input)) {
                    record(input, call, "запись в поле " + effect.field());
                }
                yield effect.returnsReceiver() ? instance : 0;
            }
        };
        if (traceTransfer(value) && effect.action() != PersistenceAccessors.Action.SELF) {
            record(value, call, "возврат из " + call.getNameAsString() + "()");
        }
        return value;
    }


    private int invoke(MethodCallExpr call, MethodDeclaration method, int owner, int[] args) {
        budget.calls--;
        budget.stack.add(method);
        PersistenceFlow callee = fork();
        callee.keys = keys.bind(call, method);
        if (budget.transactionBound) {
            // Один и тот же помощник может вызываться с транзакцией и без неё. Сохраняем
            // состояние конкретного вызова, после возврата восстанавливаем состояние вызывающего.
            boolean proxy = TransactionScopes.throughProxy(call, method);
            boolean inherited = activeAt(call) && !TransactionScopes.leavesTransaction(call, method)
                    && !(proxy && differentManager(call, method));
            boolean opens = TransactionScopes.containerManaged(method)
                    || proxy && SpringContexts.entryScope(method).established();
            callee.transactionActive = inherited || opens;
            if (!inherited && (transactionActive || opens)) {
                callee.transactionIdentity = ++budget.next;
            }
            callee.transactionManager = inherited && TransactionScopes.enclosingCallback(call).isEmpty() ? transactionManager
                    : opens ? TransactionFacts.namedManager(method) : "";
        }
        callee.exits = new ArrayList<>();
        callee.names.keySet().removeIf(k -> !k.startsWith("@"));
        callee.receiver = receiverFor(call, owner);
        callee.receiverId = owner == 0 && callee.receiver.equals(receiver) ? receiverId : owner;
        if (scan.explainPaths()) {
            callee.calls.add(scan.step(call, "вызов " + method.getNameAsString() + "()", 0));
        }
        for (int i = 0; i < args.length; i++) {
            Parameter param = method.getParameter(i);
            if (args[i] != 0) {
                callee.names.put(param.getNameAsString(), args[i]);
            }
        }
        int cost = forwardsCall(method) || projection(method) ? 0 : 1;
        budget.expandedDepth += cost;
        boolean normal = callee.block(method.getBody().orElseThrow());
        budget.expandedDepth -= cost;
        budget.stack.remove(method);
        if (normal) {
            callee.exits.add(new Exit(0, callee));
        }
        if (callee.exits.isEmpty()) {
            // Нет нормального возврата. Не делаем выводов из прежнего состояния.
            names.clear();
            entities.clear();
            closed.clear();
            return 0;
        }
        Exit first = callee.exits.getFirst();
        int value = first.value;
        for (int i = 1; i < callee.exits.size(); i++) {
            Exit exit = callee.exits.get(i);
            first.state.intersect(exit.state);
            if (value != exit.value) {
                value = 0;
            }
        }
        int returned = first.state.relations.containsKey(value) ? first.state.relations.get(value).entity : value;
        Entity onEntry = entities.get(returned);
        Map<String, Integer> locals = new HashMap<>(names);
        adopt(first.state);
        names.keySet().removeIf(k -> !k.startsWith("@"));
        locals.forEach((key, id) -> {
            if (!key.startsWith("@")) {
                names.put(key, id);
            }
        });
        Entity entity = entities.get(returned);
        // Возврат аргумента из REQUIRES_NEW не отсоединяет сущность внешней транзакции.
        boolean alreadyManaged = onEntry != null && entity != null
                && onEntry.status == Status.MANAGED && onEntry.context == entity.context;
        if (entity != null
                && !alreadyManaged
                && entity.status == Status.MANAGED
                && budget.injected.contains(entity.context)
                && endsTransaction(call, method)) {
            entities.put(returned, entity.update(entity.context, Status.DETACHED));
            record(returned, call, "завершение транзакции · сущность отсоединена");
        }
        if (returned != 0) {
            record(returned, call, "возврат из " + method.getNameAsString() + "()");
        }
        return value;
    }

    public boolean differentManager(MethodCallExpr call, MethodDeclaration target) {
        if (transactionManager.isEmpty() || TransactionScopes.enclosingCallback(call).isPresent()) {
            return false;
        }
        String other = TransactionFacts.namedManager(target);
        return !other.isEmpty() && !budget.managerAliases.getOrDefault(transactionManager, transactionManager)
                .equals(budget.managerAliases.getOrDefault(other, other));
    }

    private boolean activeAt(MethodCallExpr call) {
        if (Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration owner) {
            return scan.graph().contexts().of(owner).activeAt(call, transactionActive);
        }
        return transactionActive && !CodeContexts.isDeferred(call);
    }

    // Учитываем только подтверждённый вызов Spring-бина при явно отключённом Open Session in View.
    private boolean endsTransaction(MethodCallExpr call, MethodDeclaration method) {
        Optional<AnnotationExpr> tx = TransactionalAnnotations.transactionOf(method);
        if (tx.isEmpty()
                || !TransactionScopes.throughProxy(call, method)
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)
                || !(SpringBeans.isBean(type) || scan.graph().isInjected(call))
                || TransactionalAnnotations.supportsOnly(tx.get())
                || tx.get().toString().contains("MANDATORY")) {
            return false;
        }
        if (TransactionFacts.requiresNew(method) || differentManager(call, method)) {
            return true;
        }
        return !activeAt(call);
    }

    private void record(int id, Node node, String action) {
        if (!scan.explainPaths()) {
            return;
        }
        List<Step> path = new ArrayList<>(history.getOrDefault(id, List.of()));
        for (Step step : calls) {
            if (!path.contains(step)) {
                path.add(step);
            }
        }
        path.add(scan.step(node, action, 0));
        history.put(id, List.copyOf(path));
    }

    private void report(int id, Node site, String detail) {
        if (!reported.add(site)) {
            return;
        }
        if (!scan.explainPaths()) {
            scan.report(site, detail);
            return;
        }
        List<Step> path = new ArrayList<>(history.getOrDefault(id, List.of()));
        for (Step step : calls) {
            if (!path.contains(step)) {
                path.add(step);
            }
        }
        path.add(scan.step(site, detail, 0));
        scan.report(site, detail, path);
    }

    private void mutate(int id, String field, Node site) {
        if (!kind.checksPendingChanges() && kind != Kind.DISCARDED_MANAGED_CHANGE
                && kind != Kind.QUERY_BEFORE_EXPLICIT_FLUSH) {
            return;
        }
        PersistenceFlow.Entity entity = entities.get(id);
        if (entity == null || entity.status != Status.MANAGED) {
            return;
        }
        ClassOrInterfaceDeclaration type = scan.classes().find(entity.type).orElse(null);
        if (type != null && Annotations.has(type, "Immutable")) {
            return;
        }
        FieldDeclaration member = type == null ? null : type.getFieldByName(field).orElse(null);
        if (member == null) {
            if (!kind.checksPendingChanges()) {
                return;
            }
        } else if (member.isStatic() || member.isTransient() || Annotations.has(member, "Transient")
                || "false".equals(Evidence.annotation(member, "Column", "updatable"))) {
            return;
        }
        dirty.put(id, entity.context);
        record(id, site, "изменение " + entity.type + "." + field);
    }

    private void flushed(int context) {
        dirty.values().removeIf(owner -> owner == context);
    }

    private int operation(int owner, MethodCallExpr call, int[] args) {
        String method = call.getNameAsString();
        if (closed.contains(owner) && !method.equals("close")) {
            if (kind == Kind.SESSION) {
                report(owner, call, "Вызов " + method + " после close() у той же сессии");
            }
            return 0;
        }
        if (method.equals("flush")) {
            flushed(owner);
        }
        if (kind == Kind.CLEAR_BEFORE_FLUSH && method.equals("clear")) {
            for (Map.Entry<Integer, Integer> pending : dirty.entrySet()) {
                if (pending.getValue() == owner) {
                    report(pending.getKey(), call, "В этом контексте остались изменения. Проверьте flush() перед clear()");
                    break;
                }
            }
        }
        if (method.equals("clear") || method.equals("close")) {
            flushed(owner);
            if (method.equals("close")) {
                closed.add(owner);
            }
            record(owner, call, method + "()");
            detachAll(owner, call, method + "()");
        }
        if (args.length == 0) {
            return 0;
        }
        if (method.equals("setFlushMode") || method.equals("setHibernateFlushMode")) {
            String mode = call.getArgument(0).toString();
            if (mode.endsWith(".COMMIT") || mode.endsWith(".MANUAL")) {
                deferredFlush.add(owner);
            } else {
                deferredFlush.remove(owner);
            }
            return 0;
        }
        if (method.equals("createQuery")) {
            String jpql = AnnotationValues.text(call.getArgument(0), scan.classes()).orElse("");
            Matcher match = FROM.matcher(jpql);
            if (match.find()) {
                Optional<RepositoryFetch.Plan> plan = RepositoryFetch.plan(jpql);
                String entity = plan.map(RepositoryFetch.Plan::entity).orElse(match.group(1));
                if (args.length > 1 && (!call.getArgument(1).isClassExpr()
                        || !LocalTypes.typeName(call.getArgument(1).asClassExpr().getType()).equals(entity))) {
                    plan = Optional.empty();
                }
                queries.put(++budget.next, new Query(owner, entity, null, plan));
                return budget.next;
            }
        }
        if (Set.of("get", "find", "getReference", "load").contains(method)
                && call.getArgument(0).isClassExpr()) {
            return findEntity(owner, call);
        }
        int id = args[0];
        Entity entity = entities.get(id);
        if (method.equals("merge")) {
            if (entity != null && entity.status == Status.MANAGED && entity.context == owner) {
                return id;
            }
            if (entity != null && entity.status == Status.REMOVED && entity.context == owner) {
                invalid(id, call, entity);
            }
            int copy = ++budget.next;
            entities.put(copy, new Entity(owner, entity == null ? "" : entity.type, Status.MANAGED, false));
            if (kind == Kind.CLEAR_BEFORE_FLUSH) {
                dirty.put(copy, owner);
            }
            record(copy, call, "merge() возвращает управляемую копию");
            return copy;
        }
        if (entity == null && kind.checksPendingChanges() && method.equals("persist")
                && call.getArgument(0).isNameExpr()) {
            id = ++budget.next;
            entity = new Entity(owner, LocalTypes.typeOf(call.getArgument(0)).orElse(""), Status.NEW, false);
            entities.put(id, entity);
            names.put(reference(call.getArgument(0)), id);
        }
        if (entity == null) {
            if (kind == Kind.CLEAR_BEFORE_FLUSH && (method.equals("persist") || method.equals("remove"))) {
                // У записи без доступной ссылки остаётся хотя бы идентичность контекста.
                dirty.put(owner, owner);
                record(owner, call, method + "()");
            }
            return 0;
        }
        if (entity.context != 0 && entity.context != owner && entity.status != Status.DETACHED) {
            // Два параметра могут ссылаться на один EntityManager. Два явных открытия создают разные контексты.
            if (budget.opened.contains(entity.context) && budget.opened.contains(owner)
                    && Set.of("remove", "refresh", "lock", "persist").contains(method)) {
                invalid(id, call, entity.update(owner, Status.DETACHED));
            }
            return 0;
        }
        switch (method) {
            case "persist" -> {
                if (entity.status == Status.DETACHED) {
                    invalid(id, call, entity);
                } else {
                    if (kind == Kind.CLEAR_BEFORE_FLUSH && entity.status != Status.MANAGED) {
                        dirty.put(id, owner);
                    }
                    entities.put(id, entity.update(owner, Status.MANAGED));
                }
            }
            case "detach", "evict" -> {
                if (dirty.remove(id) != null && kind == Kind.DISCARDED_MANAGED_CHANGE) {
                    report(id, call, method + "() отсоединяет изменённую " + entity.type + " до flush()");
                }
                if (entity.status == Status.MANAGED || entity.status == Status.REMOVED) {
                    entities.put(id, entity.update(owner, Status.DETACHED));
                }
            }
            case "remove" -> {
                dirty.remove(id);
                if (entity.status == Status.DETACHED) {
                    invalid(id, call, entity);
                }
                if (entity.status == Status.MANAGED) {
                    if (kind == Kind.CLEAR_BEFORE_FLUSH) {
                        dirty.put(id, owner);
                    }
                    entities.put(id, entity.update(owner, Status.REMOVED));
                }
            }
            case "refresh", "lock" -> {
                if (method.equals("refresh")) {
                    if (dirty.remove(id) != null && kind == Kind.REFRESH_BEFORE_FLUSH && entity.status == Status.MANAGED) {
                        report(id, call, "Изменения этой сущности ещё не отправлены в БД. Проверьте flush() перед refresh()");
                    }
                }
                if (entity.status != Status.MANAGED) {
                    invalid(id, call, entity);
                }
            }
        }
        if (entities.get(id) != entity) {
            record(id, call, method + "() · " + entities.get(id).status);
        }
        return 0;
    }

    public int findEntity(int owner, MethodCallExpr call) {
        String method = call.getNameAsString();
        String type = LocalTypes.typeName(call.getArgument(0).asClassExpr().getType());
        boolean proxy = method.equals("getReference") || method.equals("load");
        EntityKey key = entityKey(owner, call).orElse(null);
        if (key != null) {
            Integer existing = managed.get(key);
            Entity entity = entities.get(existing);
            if (entity != null && entity.status == Status.MANAGED) {
                if (!proxy) {
                    loaded.add(existing + ".*");
                }
                record(existing, call, method + "() возвращает ту же сущность из контекста");
                return existing;
            }
        }
        int id = ++budget.next;
        entities.put(id, new Entity(owner, type, Status.MANAGED, proxy));
        if (key != null) {
            managed.put(key, id);
        }
        if (scan.explainPaths()) {
            history.put(id, history.getOrDefault(owner, List.of()));
        }
        record(id, call, method + "() · " + type + " под управлением контекста");
        return id;
    }

    public Optional<EntityKey> entityKey(int owner, MethodCallExpr call) {
        if (call.getArguments().size() < 2 || budget.injected.contains(owner) && !transactionActive) {
            return Optional.empty();
        }
        String key = keys.identify(call.getArgument(1));
        if (key == null) {
            return Optional.empty();
        }
        return Optional.of(new EntityKey(owner, call.getArgument(0).asClassExpr().getType().asString(), key));
    }

    private void detachAll(int owner, Node site, String action) {
        entities.replaceAll((id, entity) -> {
            if (entity.context != owner || entity.status != Status.MANAGED && entity.status != Status.REMOVED) {
                return entity;
            }
            record(id, site, action + " · сущность отсоединена");
            return entity.update(owner, Status.DETACHED);
        });
    }

    private void invalid(int id, MethodCallExpr call, Entity entity) {
        if (kind == Kind.ENTITY) {
            report(
                    id,
                    call,
                    call.getNameAsString()
                            + " получает "
                            + call.getArgument(0)
                            + " в состоянии "
                            + entity.status
                            + ". Проверьте принадлежность текущему контексту");
        }
    }

    private void loadRelation(Relation relation, MethodCallExpr call) {
        Entity entity = entities.get(relation.entity);
        if (entity == null) {
            return;
        }
        String key = relation.entity + "." + relation.name;
        if (entity.status == Status.MANAGED) {
            loaded.add(key);
        } else if (entity.status == Status.DETACHED && !loaded.contains(key)) {
            report(
                    relation.entity,
                    call,
                    "Доступ к " + relation.name + " после выхода сущности из контекста без известной инициализации");
        }
    }

    private int access(int id, Entity entity, MethodCallExpr call, String name) {
        if (kind != Kind.SESSION || entity.status == Status.NEW) {
            return 0;
        }

        if (name.equals("id") || name.equals("class")) {
            return 0;
        }
        PersistenceMembers member = PersistenceMembers.find(scan.classes(), entity.type, name, call.getNameAsString());
        if (member == PersistenceMembers.IDENTIFIER) {
            return 0;
        }
        boolean lazy = member == PersistenceMembers.LAZY;
        boolean proxy = entity.proxy && !loaded.contains(id + ".*");
        if (entity.status == Status.MANAGED) {
            if (proxy) {
                loaded.add(id + ".*");
            }
        } else if (entity.status == Status.DETACHED && proxy) {
            report(id, call, "Доступ к " + name + " после выхода сущности из контекста без известной инициализации");
            return 0;
        }
        if (!lazy) {
            return 0;
        }
        relations.put(++budget.next, new Relation(id, name));
        return budget.next;
    }
}
