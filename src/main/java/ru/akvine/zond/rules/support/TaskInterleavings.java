package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import java.util.Map.Entry;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.Violation.Step;

/** Локальный граф событий. Рёбра задают порядок выполнения, множества блокировок — взаимное исключение. */
public final class TaskInterleavings {
    public enum Kind {
        RACE,
        ATOMICITY,
        PUBLICATION
    }

    private record Issue(Kind kind, Node site, String message, List<Access> evidence) {}

    private record Launch(int parent, int task, MethodCallExpr site) {}

    public record GuardedWait(int completion, int barrier, Map<Integer, Boolean> path, BlockStmt region) {}

    public record Snapshot(String location, Map<String, TaskLocks.Hold> locks) {}

    private record Access(
            int index,
            int task,
            String key,
            Node site,
            Set<String> locks,
            boolean write,
            boolean update,
            boolean visible,
            boolean signal,
            String guard,
            Map<Integer, Boolean> branches,
            List<Launch> launches) {}

    private static final Set<String> START = Set.of(
            "start",
            "startVirtualThread",
            "execute",
            "submit",
            "fork",
            "runAsync",
            "supplyAsync");
    private static final Set<String> EXECUTORS = Set.of(
            "Executor",
            "ExecutorService",
            "ThreadPoolExecutor",
            "ScheduledExecutorService",
            "ForkJoinPool",
            "TaskExecutor",
            "AsyncTaskExecutor",
            "ThreadPoolTaskExecutor");
    private static final Set<String> ATOMICS =
            Set.of("AtomicInteger", "AtomicLong", "AtomicBoolean", "AtomicReference");
    private static final Set<String> ATOMIC_ARRAYS =
            Set.of("AtomicIntegerArray", "AtomicLongArray", "AtomicReferenceArray");
    private static final Set<String> ATOMIC_UPDATES = Set.of(
            "compareAndSet", "compareAndExchange", "incrementAndGet", "decrementAndGet", "getAndAdd", "addAndGet",
            "getAndIncrement", "getAndDecrement", "updateAndGet", "getAndUpdate", "getAndSet", "accumulateAndGet",
            "getAndAccumulate");
    private static final Set<String> ATOMIC_READS = Set.of("get", "getAcquire", "getPlain", "getOpaque");
    private static final Set<String> ATOMIC_WRITES = Set.of("set", "setRelease", "setPlain", "setOpaque", "lazySet");
    private static final PerSources<List<Issue>> CACHE = new PerSources<>();
    private final int limit;
    private final MethodDeclaration root;
    private final CallGraph graph;
    private final List<BitSet> edges = new ArrayList<>();
    private final List<Access> events = new ArrayList<>();
    private final Map<String, Integer> ends = new HashMap<>(), serial = new HashMap<>();
    private final Map<String, List<Integer>> releases = new HashMap<>(), waits = new HashMap<>();
    private final Map<String, Integer> latchCounts = new HashMap<>();
    private final Map<String, List<GuardedWait>> successfulWaits = new HashMap<>();
    private final Set<MethodCallExpr> launches = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Node, String> locals = new IdentityHashMap<>();
    private final Set<String> reassigned = new HashSet<>();
    private final Map<Integer, Boolean> branches = new HashMap<>();
    private final Map<Node, Integer> predicates = new IdentityHashMap<>();
    private final List<GuardedWait> guardedWaits = new ArrayList<>();
    private final Map<String, List<Integer>> scopeEnds = new HashMap<>();
    private final Map<Node, String> bindings = new IdentityHashMap<>();
    private final Map<Integer, Set<String>> continuousLocks = new HashMap<>();
    private final Map<MethodCallExpr, String> returnedObjects = new IdentityHashMap<>();
    private TaskMemory memory = new TaskMemory(0);
    private final Map<MethodCallExpr, MethodDeclaration> async;
    private final ProjectClasses classes;
    private TypeDeclaration<?> owner;
    private String receiver = "this";
    private int nextBranch;
    private int tasks;

    public static void inspect(Review scan, Kind kind) {
        List<TaskInterleavings.Issue> issues = CACHE.get(scan.context().sources(), files -> {
            List<Issue> result = new ArrayList<>();
            IdentityHashMap<MethodCallExpr, MethodDeclaration> async =
                    new IdentityHashMap<MethodCallExpr, MethodDeclaration>();
            scan.methods()
                    .filter(m -> m.getBody().isPresent() && TransactionScopes.isAsync(m))
                    .forEach(m -> scan.graph().callsTo(m).forEach(call -> {
                        if ((scan.graph().isInjected(call.site())
                                        || m.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration c
                                                && SpringBeans.isBean(c))
                                && TransactionScopes.throughProxy(call.site(), m)
                                && scan.graph().targetsOf(call.site()).size() == 1) {
                            async.put(call.site(), m);
                        }
                    }));
            scan.methods()
                    .filter(m -> m.getBody().isPresent()
                            && m.getParentNode().orElse(null) instanceof TypeDeclaration<?>
                            && m.findFirst(
                                            MethodCallExpr.class,
                                            c -> async.containsKey(c) || startsTask(c.getNameAsString()))
                                    .isPresent())
                    .forEach(m -> new TaskInterleavings(m, async, scan.classes(), scan.graph()).check(result));
            return List.copyOf(result);
        });
        Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        issues.stream().filter(i -> i.kind == kind && reported.add(i.site)).forEach(i -> {
            if (!scan.explainPaths()) {
                scan.report(i.site, i.message);
                return;
            }
            List<Step> path = new ArrayList<>();
            for (Access access : i.evidence) {
                for (Launch launch : access.launches) {
                    Step step = scan.step(
                            launch.site,
                            "запуск задачи " + launch.task + " через " + launch.site.getNameAsString() + "()",
                            launch.parent);
                    if (!path.contains(step)) {
                        path.add(step);
                    }
                }
                String action = access.update ? "чтение и обновление" : access.write ? "запись" : "чтение";
                path.add(scan.step(access.site, action + " " + access.site, access.task));
            }
            scan.report(i.site, i.message, path);
        });
    }

    private static final class Lane {
        final int id;
        int previous = -1;
        TaskLocks locks = new TaskLocks();
        final Map<Node, List<Snapshot>> snapshots = new IdentityHashMap<>();
        List<Snapshot> checked = List.of();
        String guard;
        int conditional;
        int depth;
        final List<Launch> launches;

        public Lane() {
            id = 0;
            launches = List.of();
        }

        public Lane(int id, Lane parent, MethodCallExpr site) {
            this.id = id;
            ArrayList<TaskInterleavings.Launch> path = new ArrayList<>(parent.launches);
            path.add(new Launch(parent.id, id, site));
            launches = List.copyOf(path);
        }
    }

    private TaskInterleavings(
            MethodDeclaration method,
            Map<MethodCallExpr, MethodDeclaration> async,
            ProjectClasses classes,
            CallGraph graph) {
        this.root = method;
        this.graph = graph;
        this.limit = AnalysisRun.of(method).map(AnalysisRun::eventLimit).orElse(2048);
        this.classes = classes;
        this.async = async;
        owner = (TypeDeclaration<?>) method.getParentNode().orElseThrow();
        method.findAll(AssignExpr.class)
                .forEach(a -> reassigned.add(a.getTarget().toString()));
        visitMethod(method, new Lane());
    }

    private int step(Lane lane) {
        if (edges.size() >= limit) {
            return -1;
        }
        int i = edges.size();
        edges.add(new BitSet());
        edge(lane.previous, i);
        lane.previous = i;
        return i;
    }

    private void edge(Integer from, int to) {
        if (from != null && from >= 0 && to >= 0) {
            edges.get(from).set(to);
        }
    }

    private void visitMethod(MethodDeclaration method, Lane lane) {
        if (lane.depth >= 6 || method.getBody().isEmpty()) {
            return;
        }
        String monitor = "monitor:" + (method.isStatic() ? owner.getNameAsString() + ".class" : receiver);
        String oldGuard = lane.guard;
        if (method.isSynchronized()) {
            lane.locks.enter(monitor);
        }
        lane.depth++;
        visit(method.getBody().get(), lane);
        lane.depth--;
        lane.guard = oldGuard;
        if (method.isSynchronized()) {
            lane.locks.leave(monitor);
        }
    }

    public String helper(String name, List<Expression> args, Lane lane) {
        List<MethodDeclaration> methods = owner.getMethodsByName(name).stream()
                .filter(m -> m.getParameters().size() == args.size())
                .toList();
        if (methods.size() != 1 || lane.depth >= 6) {
            return null;
        }
        IdentityHashMap<Node, String> saved = new IdentityHashMap<>(bindings);
        bind(methods.getFirst(), args);
        visitMethod(methods.getFirst(), lane);
        String result = returnedReference(methods.getFirst());
        bindings.clear();
        bindings.putAll(saved);
        return result;
    }

    public String returnedReference(MethodDeclaration method) {
        if (method.getType().isVoidType() || method.getType().isPrimitiveType() || method.getBody().isEmpty()) {
            return null;
        }
        BlockStmt body = method.getBody().get();
        if (body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt result)) {
            return null;
        }
        return result.getExpression().filter(this::referenceSource).map(this::key).orElse(null);
    }

    private void bind(MethodDeclaration method, List<Expression> args) {
        List<String> objects = args.stream().map(this::key).toList();
        for (int i = 0; i < args.size(); i++) {
            Parameter param = method.getParameter(i);
            if (objects.get(i) != null && !param.getType().isPrimitiveType()) {
                bindings.put(param, objects.get(i));
            }
        }
    }

    // У неизменяемого захваченного флага одно значение в родителе и во всех дочерних задачах.
    // Поля, результат вызова и локальные значения повторных вызовов здесь объединять нельзя.
    private int predicate(Expression expression) {
        Expression e = Nodes.unwrap(expression);
        if (e instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return -predicate(u.getExpression());
        }
        if (e instanceof NameExpr name && !reassigned.contains(name.getNameAsString())) {
            Node decl = LocalTypes.findDeclaration(e).orElse(null);
            if (decl != null
                    && decl.findAncestor(MethodDeclaration.class).orElse(null) == root
                    && decl.findAncestor(LambdaExpr.class).isEmpty()
                    && (decl instanceof Parameter
                            || decl instanceof VariableDeclarator
                                    && decl.findAncestor(ForStmt.class).isEmpty()
                                    && decl.findAncestor(ForEachStmt.class).isEmpty()
                                    && decl.findAncestor(WhileStmt.class).isEmpty()
                                    && decl.findAncestor(DoStmt.class).isEmpty())) {
                return predicates.computeIfAbsent(decl, ignored -> ++nextBranch);
            }
        }
        return ++nextBranch;
    }

    private void visit(Node node, Lane lane) {
        if (edges.size() >= limit
                || node instanceof LambdaExpr
                || node instanceof MethodReferenceExpr
                || node instanceof BodyDeclaration<?> && !(node instanceof VariableDeclarator)) {
            return;
        }
        if (node instanceof SynchronizedStmt s) {
            String monitor = key(s.getExpression());
            String lock = monitor == null ? null : "monitor:" + monitor;
            lane.locks.enter(lock);
            visit(s.getBody(), lane);
            lane.locks.leave(lock);
        } else if (node instanceof TryStmt attempt && handlesRejectionOnly(attempt)) {
            // Если единственная отправка отклонена, обработчик выполняется вместо задачи.
            int id = ++nextBranch;
            branches.put(id, true);
            visit(attempt.getTryBlock(), lane);
            branches.put(id, false);
            lane.conditional++;
            visit(attempt.getCatchClauses().get(0).getBody(), lane);
            lane.conditional--;
            branches.remove(id);
            attempt.getFinallyBlock().ifPresent(b -> visit(b, lane));
        } else if (node instanceof IfStmt branch) {
            visitBranch(branch, lane);
        } else if (node instanceof WhileStmt loop && TaskSignals.spinWait(loop)) {
            visit(loop.getCondition(), lane);
            Expression signal = TaskSignals.observed(loop.getCondition(), false);
            if (signal != null) {
                lane.guard = signalKey(signal, lane);
            }
        } else if (node instanceof AssignExpr a) {
            visitAddress(a.getTarget(), lane);
            visit(a.getValue(), lane);
            String name = location(a.getTarget(), 0);
            if (name != null && a.getOperator() == AssignExpr.Operator.ASSIGN) {
                Integer end = ends.get(key(a.getValue()));
                if (end != null && lane.conditional == 0) {
                    ends.put(name, end);
                } else {
                    ends.remove(name);
                }
            }
            boolean update = a.getOperator() != AssignExpr.Operator.ASSIGN || depends(a.getValue(), name, lane);
            access(
                    a.getTarget(),
                    name,
                    lane,
                    true,
                    update,
                    a.getValue().isBooleanLiteralExpr()
                            && a.getValue().asBooleanLiteralExpr().getValue());
            rememberAssignment(a, name, lane);
        } else if (node instanceof UnaryExpr u
                && (u.isPostfix()
                        || u.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT
                        || u.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT)) {
            Expression target = u.getExpression();
            visitAddress(target, lane);
            access(target, key(target), lane, true, true, false);
        } else if (node instanceof VariableDeclarator v && v.getInitializer().isPresent()) {
            Expression init = v.getInitializer().get();
            visit(init, lane);
            if (lane.id != 0 && fresh(init)) {
                bindings.put(v, local(v) + "@" + lane.id);
            } else if (TaskMemory.stableReference(v)) {
                String object = key(init);
                if (object != null && !object.equals(local(v)) && referenceSource(init)) {
                    bindings.put(v, object);
                }
            }
            if (init.isArrayCreationExpr() || init.isArrayInitializerExpr() || init.isObjectCreationExpr()) {
                memory.constructed(bindings.getOrDefault(v, local(v)), init, classes, this::key);
            }
            List<Snapshot> sources = dependencies(init, lane);
            if (!sources.isEmpty() && !ConstantValues.isReassigned(v)) {
                lane.snapshots.put(v, sources);
            }
        } else if (node instanceof MethodCallExpr call) {
            call(call, lane);
        } else if (node instanceof FieldAccessExpr || node instanceof NameExpr || node instanceof ArrayAccessExpr) {
            Expression e = (Expression) node;
            visitAddress(e, lane);
            access(e, location(e, 0), lane, false, false, false);
        } else {
            for (Node child : node.getChildNodes()) {
                visit(child, lane);
            }
        }
    }

    /** Вычисление адреса может само вызывать код, например current.get().field или holder().values[i]. */
    public void visitAddress(Expression expression, Lane lane) {
        Expression target = Nodes.unwrap(expression);
        Expression base;
        if (target instanceof FieldAccessExpr field) {
            base = field.getScope();
        } else if (target instanceof ArrayAccessExpr array) {
            base = array.getName();
        } else {
            return;
        }
        if (!base.isThisExpr() && (!base.isNameExpr()
                || LocalTypes.findDeclaration(base).flatMap(Node::getParentNode).orElse(null) instanceof FieldDeclaration)) {
            visit(base, lane);
        }
        if (target instanceof ArrayAccessExpr array) {
            visit(array.getIndex(), lane);
        }
    }

    public void visitBranch(IfStmt branch, Lane lane) {
        Expression condition = branch.getCondition();
        visit(condition, lane);
        int test = predicate(condition);
        int id = Math.abs(test);
        Boolean outer = branches.put(id, test > 0);
        String oldGuard = lane.guard;
        List<Snapshot> previousChecks = lane.checked;
        lane.checked = dependencies(condition, lane);
        TaskLocks oldLocks = lane.locks.copy();
        TaskMemory previousMemory = memory.copy();
        lane.conditional++;
        boolean thenPossible = outer == null || outer == (test > 0);
        boolean elsePossible = outer == null || outer == (test < 0);
        if (thenPossible) {
            assume(condition, true, lane);
            visit(branch.getThenStmt(), lane);
        }
        TaskLocks thenLocks = lane.locks;
        TaskMemory thenMemory = memory;
        String thenGuard = lane.guard;
        lane.locks = oldLocks;
        memory = previousMemory;
        lane.guard = oldGuard;
        branches.put(id, test < 0);
        if (elsePossible) {
            assume(condition, false, lane);
            branch.getElseStmt().ifPresent(s -> visit(s, lane));
        }
        lane.conditional--;
        lane.checked = previousChecks;
        if (!elsePossible || branch.getElseStmt().filter(TaskSignals::exits).isPresent()) {
            lane.locks = thenLocks;
            memory = thenMemory;
            lane.guard = thenGuard;
        } else if (thenPossible && !TaskSignals.exits(branch.getThenStmt())) {
            lane.locks.retainCommon(thenLocks);
            memory.retainCommon(thenMemory);
            lane.guard = oldGuard;
        }
        if (outer == null) {
            branches.remove(id);
        } else {
            branches.put(id, outer);
        }
    }

    public void assume(Expression condition, boolean branch, Lane lane) {
        Expression signal = TaskSignals.observed(condition, branch);
        if (signal == null) {
            return;
        }
        if (signal instanceof MethodCallExpr call && call.getScope().isPresent()) {
            String handle = key(call.getScope().get());
            if (call.getNameAsString().equals("tryLock")) {
                lane.locks.enter(TaskLocks.explicit(handle));
                return;
            }
            if (handle != null && (call.getNameAsString().equals("await") && call.getArguments().size() == 2
                    || call.getNameAsString().equals("tryAcquire") && call.getArguments().isEmpty())) {
                String protocol = call.getNameAsString().equals("await") ? "latch:" : "permit:";
                successfulWaits.computeIfAbsent(protocol + handle, ignored -> new ArrayList<>())
                        .add(new GuardedWait(-1, step(lane), Map.copyOf(branches), TaskSignals.successfulRegion(call)));
                return;
            }
        }
        String observed = signalKey(signal, lane);
        if (observed != null) {
            lane.guard = observed;
        }
    }

    public String signalKey(Expression signal, Lane lane) {
        if (signal.isNameExpr()) {
            Node declaration = LocalTypes.findDeclaration(signal).orElse(null);
            List<Snapshot> snapshots = lane.snapshots.getOrDefault(declaration, List.of());
            if (snapshots.size() == 1) {
                return snapshots.getFirst().location();
            }
        }
        return getKey(signal);
    }

    public void rememberAssignment(AssignExpr assignment, String location, Lane lane) {
        if (location == null || assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
            return;
        }
        Expression value = Nodes.unwrap(assignment.getValue());
        if (assignment.getTarget().isNameExpr()) {
            Node declaration = LocalTypes.findDeclaration(assignment.getTarget()).orElse(null);
            if (declaration instanceof VariableDeclarator v
                    && !(v.getParentNode().orElse(null) instanceof FieldDeclaration)) {
                if (lane.conditional == 0) {
                    lane.snapshots.put(v, dependencies(value, lane));
                } else {
                    lane.snapshots.remove(v);
                }
            }
        }
        if (value.isObjectCreationExpr() || value.isArrayCreationExpr()) {
            String object = local(value) + "@" + lane.id;
            memory.assign(location, object);
            memory.constructed(object, value, classes, this::key);
        } else {
            memory.assign(location, referenceSource(value) ? key(value) : null);
        }
    }

    public boolean referenceSource(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isThisExpr() || value.isArrayAccessExpr()) {
            return true;
        }
        if (value instanceof MethodCallExpr call) {
            return returnedObjects.containsKey(call) || call.getNameAsString().equals("readLock")
                    || call.getNameAsString().equals("writeLock");
        }
        if (!value.isNameExpr() && !value.isFieldAccessExpr()) {
            return false;
        }
        Node declaration = LocalTypes.findDeclaration(value).orElse(null);
        return !(declaration instanceof VariableDeclarator v && v.getType().isPrimitiveType())
                && !(declaration instanceof Parameter parameter && parameter.getType().isPrimitiveType());
    }

    private boolean handlesRejectionOnly(TryStmt attempt) {
        if (!attempt.getResources().isEmpty()
                || attempt.getCatchClauses().size() != 1
                || !Set.of("RejectedExecutionException", "java.util.concurrent.RejectedExecutionException")
                        .contains(
                                attempt.getCatchClauses().get(0).getParameter().getTypeAsString())
                || attempt.getTryBlock().getStatements().size() != 1
                || !(attempt.getTryBlock().getStatement(0) instanceof ExpressionStmt stmt)) {
            return false;
        }
        Expression expression = stmt.getExpression();
        if (expression instanceof VariableDeclarationExpr vars
                && vars.getVariables().size() == 1) {
            expression = vars.getVariable(0).getInitializer().orElse(null);
        }
        return expression instanceof MethodCallExpr call
                && Set.of("execute", "submit").contains(call.getNameAsString())
                && call.getScope()
                        .flatMap(LocalTypes::typeOf)
                        .filter(EXECUTORS::contains)
                        .isPresent();
    }

    // Один и тот же оператор вызова фабрики многократно выполняется в разных задачах.
    // Объекты различны, только если все возвраты ведут к new в самой фабрике.
    private boolean fresh(Expression init) {
        Expression source = Nodes.unwrap(init);
        if (source.isObjectCreationExpr() || source.isArrayCreationExpr()) {
            return true;
        }
        if (!(source instanceof MethodCallExpr call) || graph.targetsOf(call).size() != 1) {
            return false;
        }
        MethodDeclaration target = graph.targetsOf(call).getFirst();
        if (target.getBody().isEmpty() || target.getType().isPrimitiveType()) {
            return false;
        }
        boolean found = false;
        for (ReturnStmt ret : target.getBody().get().findAll(ReturnStmt.class)) {
            if (ret.findAncestor(MethodDeclaration.class).orElse(null) != target
                    || ret.findAncestor(LambdaExpr.class).isPresent()) {
                continue;
            }
            Expression value = ret.getExpression().map(Nodes::unwrap).orElse(null);
            if (value instanceof NameExpr name) {
                Node ref = LocalTypes.findDeclaration(name).orElse(null);
                if (!(ref instanceof VariableDeclarator v)
                        || v.getParentNode().orElse(null) instanceof FieldDeclaration
                        || v.findAncestor(MethodDeclaration.class).orElse(null) != target
                        || ConstantValues.isReassigned(v)) {
                    return false;
                }
                value = v.getInitializer().map(Nodes::unwrap).orElse(null);
            }
            if (!(value instanceof ObjectCreationExpr || value instanceof ArrayCreationExpr)) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private void call(MethodCallExpr call, Lane lane) {
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        String method = call.getNameAsString();
        if (scope != null && !scope.isThisExpr()) {
            visit(scope, lane);
        }
        String handle = key(scope);
        returnedObjects.remove(call);
        if (handle != null && async.containsKey(call) && launches.add(call)) {
            launchAsync(call, async.get(call), handle, lane);
            launches.remove(call);
            return;
        }
        if ((method.equals("allOf") || method.equals("anyOf"))
                && scope != null
                && Set.of("CompletableFuture", "java.util.concurrent.CompletableFuture")
                        .contains(scope.toString())) {
            for (Expression arg : call.getArguments()) {
                visit(arg, lane);
            }
            // Составной future не блокирует поток. У anyOf порядок доказан лишь тогда,
            // когда при любом выборе завершится одна и та же задача.
            int barrier = step(new Lane());
            if (method.equals("allOf")) {
                for (Expression arg : call.getArguments()) {
                    edge(ends.get(key(arg)), barrier);
                }
            } else if (!call.getArguments().isEmpty()) {
                Integer first = ends.get(key(call.getArgument(0)));
                if (first != null && call.getArguments().stream().allMatch(arg -> first.equals(ends.get(key(arg))))) {
                    edge(first, barrier);
                }
            }
            ends.put(resultKey(call), barrier);
            return;
        }
        StageTrigger trigger = StageTrigger.of(method);
        if (trigger != StageTrigger.START && scope != null && !launches.contains(call)
                && call.getArguments().size() > trigger.actionIndex()
                && (ends.containsKey(handle) || LocalTypes.typeOf(scope)
                        .filter(type -> type.equals("CompletableFuture") || type.equals("CompletionStage")).isPresent())) {
            if (trigger.actionIndex() == 1) {
                visit(call.getArgument(0), lane);
            }
            launches.add(call);
            launch(call, initializer(call.getArgument(trigger.actionIndex())), resultKey(call), scope, lane, trigger);
            launches.remove(call);
            return;
        }
        if (START.contains(method) && !launches.contains(call)) {
            Expression work = null;
            boolean fork = method.equals("fork")
                    && scope != null
                    && handle != null
                    && ProtocolFlow.structured(
                            call, LocalTypes.findDeclaration(scope).orElse(null));
            if (method.equals("start") && scope != null && call.getArguments().isEmpty()) {
                Expression source = initializer(scope);
                if (source instanceof ObjectCreationExpr ctor
                        && ctor.getType().getNameAsString().equals("Thread")
                        && !ctor.getArguments().isEmpty()) {
                    work = ctor.getArgument(0);
                } else if (source instanceof MethodCallExpr unstarted && unstarted.getNameAsString().equals("unstarted")
                        && unstarted.getArguments().size() == 1
                        && unstarted.getScope().filter(TaskSignals::threadBuilder).isPresent()) {
                    work = unstarted.getArgument(0);
                }
            } else if (method.equals("start") && call.getArguments().size() == 1 && TaskSignals.threadBuilder(scope)) {
                work = call.getArgument(0);
            } else if (!method.equals("start") && !call.getArguments().isEmpty() && scope != null) {
                boolean executor = method.equals("submit") || method.equals("execute");
                boolean supported = executor
                        ? LocalTypes.typeOf(scope).filter(EXECUTORS::contains).isPresent()
                                || initializer(scope) instanceof MethodCallExpr factory
                                        && factory.getScope()
                                                .filter(s -> s.toString().endsWith("Executors"))
                                                .isPresent()
                        : method.equals("fork")
                                ? fork
                                : method.equals("startVirtualThread")
                                        ? scope.toString().equals("Thread")
                                        : Set.of("CompletableFuture", "java.util.concurrent.CompletableFuture")
                                                .contains(scope.toString());
                if (supported) {
                    work = call.getArgument(0);
                }
            }
            if (work != null) {
                launches.add(call);
                String result = method.equals("start") && call.getArguments().isEmpty() ? handle : resultKey(call);
                launch(call, initializer(work), result, scope, lane, StageTrigger.START);
                if (fork) {
                    // Subtask.get() не ждёт. Полный барьер возможен для обычной области без досрочного выхода.
                    Integer end = ends.remove(result);
                    if (end != null
                            && initializer(scope) instanceof ObjectCreationExpr init
                            && init.getType().getNameAsString().equals("StructuredTaskScope")) {
                        scopeEnds
                                .computeIfAbsent(handle, k -> new ArrayList<>())
                                .add(end);
                    }
                }
                launches.remove(call);
                return;
            }
        }
        for (Expression arg : call.getArguments()) {
            visit(arg, lane);
        }
        if (handle != null && (method.equals("get") || method.equals("set") || method.equals("remove"))
                && TaskMemory.threadLocal(scope)) {
            if (method.equals("get") && call.getArguments().isEmpty()) {
                String value = memory.localValue(handle, initializer(scope), this::key);
                if (value != null) {
                    returnedObjects.put(call, value);
                }
            } else if (method.equals("set") && call.getArguments().size() == 1) {
                Expression value = call.getArgument(0);
                memory.setLocal(handle, fresh(value) ? local(value) + "@" + lane.id : key(value));
            } else if (method.equals("remove")) {
                memory.setLocal(handle, null);
            }
            return;
        }
        if (handle != null && (call.getArguments().isEmpty() && (method.equals("join") || method.equals("get"))
                || method.equals("get") && call.getArguments().size() == 2)) {
            if (ends.containsKey(handle)) {
                await(lane, ends.get(handle), call);
            }
            if (method.equals("join")) {
                for (int end : scopeEnds.getOrDefault(handle, List.of())) {
                    await(lane, end, call);
                }
            }
        }
        if (handle != null && call.getArguments().isEmpty()) {
            switch (method) {
                case "lock", "lockInterruptibly" -> lane.locks.enter(TaskLocks.explicit(handle));
                case "unlock" -> lane.locks.leave(TaskLocks.explicit(handle));
                case "countDown", "await" -> {
                    if (lane.conditional == 0 && initializer(scope) instanceof ObjectCreationExpr c
                            && c.getType().getNameAsString().equals("CountDownLatch")
                            && c.getArguments().size() == 1
                            && c.getArgument(0).isIntegerLiteralExpr()) {
                        int count = c.getArgument(0)
                                .asIntegerLiteralExpr()
                                .asNumber()
                                .intValue();
                        if (count > 0) {
                            String latch = "latch:" + handle;
                            latchCounts.put(latch, count);
                            (method.equals("await") ? waits : releases)
                                    .computeIfAbsent(latch, k -> new ArrayList<>())
                                    .add(step(lane));
                        }
                    }
                }
                case "release", "acquire", "acquireUninterruptibly" -> {
                    if (lane.conditional == 0 && initializer(scope) instanceof ObjectCreationExpr semaphore
                            && semaphore.getType().getNameAsString().equals("Semaphore")
                            && !semaphore.getArguments().isEmpty()
                            && ConstantValues.evaluate(semaphore.getArgument(0)).filter(Long.valueOf(0)::equals).isPresent()) {
                        String permit = "permit:" + handle;
                        latchCounts.put(permit, 1);
                        (method.equals("release") ? releases : waits)
                                .computeIfAbsent(permit, ignored -> new ArrayList<>()).add(step(lane));
                    }
                }
            }
        }
        if (handle != null && !call.getArguments().isEmpty() && atomicArrayAccess(call, handle, lane)) {
            return;
        }
        boolean readAtomic =
                ATOMIC_READS.contains(method) && call.getArguments().isEmpty();
        boolean writeAtomic =
                ATOMIC_WRITES.contains(method) && call.getArguments().size() == 1;
        if (handle != null
                && (readAtomic || writeAtomic)
                && LocalTypes.typeOf(scope).filter(ATOMICS::contains).isPresent()) {
            String memory = handle + ".atomic";
            boolean ordered = !method.endsWith("Plain") && !method.endsWith("Opaque");
            boolean update = writeAtomic && depends(call.getArgument(0), memory, lane);
            boolean signal = writeAtomic && call.getArgument(0) instanceof BooleanLiteralExpr flag && flag.getValue()
                    && !TaskSignals.alreadyTrue(scope);
            if (edges.size() < limit) {
                events.add(new Access(
                        step(lane),
                        lane.id,
                        memory,
                        call,
                        lane.locks.names(),
                        writeAtomic,
                        update,
                        ordered,
                        signal,
                        lane.guard,
                        Map.copyOf(branches),
                        lane.launches));
            }
            return;
        }
        if (scope != null
                && handle != null
                && ATOMIC_UPDATES.contains(method)
                && LocalTypes.typeOf(scope).filter(ATOMICS::contains).isPresent()
                && edges.size() < limit) {
            String cell = handle + ".atomic";
            boolean split = method.equals("getAndSet") && call.getArguments().size() == 1
                    && depends(call.getArgument(0), cell, lane);
            access(scope, cell, lane, true, split, false);
            return;
        }
        String location = varHandle(call);
        if (location != null) {
            boolean read = method.startsWith("get") && !method.startsWith("getAnd");
            boolean ordered = Set.of(
                            "getAcquire",
                            "setRelease",
                            "getVolatile",
                            "setVolatile",
                            "compareAndSet",
                            "compareAndExchange",
                            "getAndAdd",
                            "getAndSet")
                    .contains(method);
            boolean signal = method.startsWith("set")
                    && call.getArguments().size() == 2
                    && call.getArgument(1).isBooleanLiteralExpr()
                    && call.getArgument(1).asBooleanLiteralExpr().getValue();
            if (edges.size() < limit) {
                events.add(new Access(
                        step(lane),
                        lane.id,
                        location,
                        call,
                        lane.locks.names(),
                        !read,
                        false,
                        ordered,
                        signal,
                        lane.guard,
                        Map.copyOf(branches),
                        lane.launches));
            }
            return;
        }
        if (scope == null || scope.isThisExpr()) {
            String result = helper(method, call.getArguments(), lane);
            if (result != null) {
                returnedObjects.put(call, result);
            }
        } else if (handle != null && lane.depth < 6 && graph.targetsOf(call).size() == 1) {
            MethodDeclaration target = graph.targetsOf(call).getFirst();
            if (target.getParentNode().orElse(null) instanceof TypeDeclaration<?> type
                    && !target.isStatic()
                    && !async.containsKey(call)
                    && target.getParameters().size() == call.getArguments().size()) {
                TypeDeclaration<?> previous = owner;
                String before = receiver;
                IdentityHashMap<Node, String> saved = new IdentityHashMap<>(bindings);
                bind(target, call.getArguments());
                owner = type;
                receiver = handle;
                visitMethod(target, lane);
                String result = returnedReference(target);
                if (result != null) {
                    returnedObjects.put(call, result);
                }
                bindings.clear();
                bindings.putAll(saved);
                receiver = before;
                owner = previous;
            }
        }
    }

    public String arrayCell(MethodCallExpr call, String handle) {
        if (handle == null || call.getArguments().isEmpty() || call.getScope().isEmpty()
                || LocalTypes.typeOf(call.getScope().get()).filter(ATOMIC_ARRAYS::contains).isEmpty()) {
            return null;
        }
        Expression index = Nodes.unwrap(call.getArgument(0));
        String offset = ConstantValues.evaluate(index).filter(Long.class::isInstance).map(Object::toString).orElse(null);
        if (offset == null && index.isNameExpr() && !reassigned.contains(index.toString())) {
            Node declaration = LocalTypes.findDeclaration(index).orElse(null);
            if (declaration != null && declaration.findAncestor(MethodDeclaration.class).orElse(null) == root
                    && declaration.findAncestor(LambdaExpr.class).isEmpty()) {
                offset = local(declaration);
            }
        }
        return offset == null ? null : handle + "[" + offset + "].atomic";
    }

    public boolean atomicArrayAccess(MethodCallExpr call, String handle, Lane lane) {
        String method = call.getNameAsString();
        boolean read = ATOMIC_READS.contains(method) && call.getArguments().size() == 1;
        boolean write = ATOMIC_WRITES.contains(method) && call.getArguments().size() == 2;
        if (!read && !write && !ATOMIC_UPDATES.contains(method)) {
            return false;
        }
        String cell = arrayCell(call, handle);
        if (cell == null) {
            return false;
        }
        boolean update = (write || method.equals("getAndSet")) && call.getArguments().size() == 2
                && depends(call.getArgument(1), cell, lane);
        access(call, cell, lane, !read, update, false);
        return true;
    }

    private String varHandle(MethodCallExpr c) {
        if (c.getArguments().isEmpty()
                || c.getScope().isEmpty()
                || !Set.of(
                                "get",
                                "getOpaque",
                                "set",
                                "setOpaque",
                                "getAcquire",
                                "setRelease",
                                "getVolatile",
                                "setVolatile",
                                "compareAndSet",
                                "compareAndExchange",
                                "getAndAdd",
                                "getAndSet")
                        .contains(c.getNameAsString())) {
            return null;
        }
        if (!(initializer(c.getScope().get()) instanceof MethodCallExpr lookup)
                || !lookup.getNameAsString().equals("findVarHandle")
                || lookup.getArguments().size() != 3
                || !lookup.getArgument(1).isStringLiteralExpr()) {
            return null;
        }
        String target = key(c.getArgument(0));
        return target == null
                ? null
                : target + "." + lookup.getArgument(1).asStringLiteralExpr().asString();
    }

    private void launchAsync(MethodCallExpr call, MethodDeclaration method, String bean, Lane caller) {
        if (method.getParameters().size() != call.getArguments().size()) {
            return;
        }
        for (Expression value : call.getArguments()) {
            visit(value, caller);
        }
        IdentityHashMap<Node, String> saved = new IdentityHashMap<>(bindings);
        bind(method, call.getArguments());
        Lane worker = new Lane(++tasks, caller, call);
        worker.previous = step(caller);
        TypeDeclaration<?> previousOwner = owner;
        String previousReceiver = receiver;
        owner = (TypeDeclaration<?>) method.getParentNode().orElseThrow();
        receiver = bean;
        TaskMemory callerMemory = memory;
        memory = memory.fork(worker.id);
        visitMethod(method, worker);
        memory = callerMemory;
        receiver = previousReceiver;
        owner = previousOwner;
        bindings.clear();
        bindings.putAll(saved);
        ends.put(resultKey(call), worker.previous);
    }

    public static boolean startsTask(String method) {
        return START.contains(method) || StageTrigger.of(method) != StageTrigger.START;
    }

    public void connectPredecessors(MethodCallExpr call, Expression scope, StageTrigger trigger, int start) {
        if (trigger == StageTrigger.START) {
            return;
        }
        Integer first = ends.get(key(scope));
        if (trigger == StageTrigger.PREVIOUS) {
            edge(first, start);
            return;
        }
        Integer second = ends.get(key(call.getArgument(0)));
        if (trigger == StageTrigger.BOTH) {
            edge(first, start);
            edge(second, start);
        } else if (first != null && first.equals(second)) {
            // applyToEither(a, ...) и его аналоги не ждут проигравший этап.
            edge(first, start);
        }
    }

    private void launch(MethodCallExpr call, Expression work, String result, Expression scope, Lane caller,
                        StageTrigger trigger) {
        int executorIndex = trigger.actionIndex() + 1;
        Expression executor = call.getNameAsString().endsWith("Async")
                ? (call.getArguments().size() == executorIndex + 1 ? call.getArgument(executorIndex) : null)
                : scope;
        if (trigger == StageTrigger.START && executor != null && TaskSignals.directExecutor(initializer(executor))) {
            if (work instanceof LambdaExpr lambda) {
                visit(lambda.getBody(), caller);
            } else if (work instanceof MethodReferenceExpr reference) {
                boundReference(reference, caller);
            }
            if (result != null) {
                ends.put(result, step(caller));
            }
            return;
        }
        Lane worker = new Lane(++tasks, caller, call);
        worker.previous = step(caller);
        int start = step(worker);
        connectPredecessors(call, scope, trigger, start);
        String pool = key(executor);
        boolean single = pool != null
                && initializer(executor) instanceof MethodCallExpr factory
                && (factory.getNameAsString().equals("newSingleThreadExecutor")
                        || factory.getNameAsString().equals("newFixedThreadPool")
                                && factory.getArguments().size() == 1
                                && factory.getArgument(0).toString().equals("1"));
        // Разные отправители могут подать задачи в любом порядке. Взаимное исключение всё равно сохраняется.
        String queue = caller.id + ":" + pool;
        boolean fifo = single && trigger == StageTrigger.START && caller.conditional == 0;
        if (single) {
            worker.locks.enter("executor:" + pool);
        }
        if (fifo) {
            edge(serial.get(queue), start);
        }
        IdentityHashMap<Node, String> saved = new IdentityHashMap<>(bindings);
        TaskMemory callerMemory = memory;
        memory = memory.fork(worker.id);
        if (work instanceof LambdaExpr lambda) {
            visit(lambda.getBody(), worker);
        }
        if (work instanceof MethodReferenceExpr ref) {
            boundReference(ref, worker);
        }
        if (call.getNameAsString().startsWith("thenCompose") && work instanceof LambdaExpr lambda) {
            composedStage(lambda).map(this::key).map(ends::get).ifPresent(end -> edge(end, step(worker)));
        }
        memory = callerMemory;
        bindings.clear();
        bindings.putAll(saved);
        if (result != null) {
            ends.put(result, worker.previous);
        }
        if (fifo) {
            serial.put(queue, worker.previous);
        }
    }

    public void boundReference(MethodReferenceExpr ref, Lane worker) {
        Expression scope = ref.getScope();
        if (scope.isThisExpr()) {
            helper(ref.getIdentifier(), List.of(), worker);
            return;
        }
        Node declaration = scope.isTypeExpr()
                ? LocalTypes.findDeclaration(ref, scope.toString()).orElse(null)
                : LocalTypes.findDeclaration(scope).orElse(null);
        if (declaration == null) {
            return;
        }
        TypeDeclaration<?> target = LocalTypes.declaredType(declaration).flatMap(classes::find).orElse(null);
        String instance = key(scope);
        if (instance == null) {
            String name = declaration.getParentNode().orElse(null) instanceof FieldDeclaration
                    ? receiver + "." + scope : local(declaration);
            instance = memory.referencedBy(bindings.getOrDefault(declaration, name));
        }
        if (target == null) {
            return;
        }
        String previousReceiver = receiver;
        TypeDeclaration<?> previousOwner = owner;
        receiver = instance;
        owner = target;
        helper(ref.getIdentifier(), List.of(), worker);
        owner = previousOwner;
        receiver = previousReceiver;
    }

    public static Optional<Expression> composedStage(LambdaExpr lambda) {
        if (!(lambda.getBody() instanceof BlockStmt block)) {
            return lambda.getExpressionBody();
        }
        if (!(block.getStatements().getLast().orElse(null) instanceof ReturnStmt result)) {
            return Optional.empty();
        }
        // Ранний возврат другой задачи не позволяет установить общий барьер.
        if (block.findFirst(ReturnStmt.class, statement -> statement != result
                && statement.findAncestor(LambdaExpr.class).orElse(null) == lambda).isPresent()) {
            return Optional.empty();
        }
        return result.getExpression();
    }

    private String resultKey(MethodCallExpr call) {
        if (call.getParentNode().orElse(null) instanceof VariableDeclarator v) {
            return local(v);
        }
        return "stage@" + local(call);
    }

    private String local(Node n) {
        return locals.computeIfAbsent(n, k -> "#" + locals.size());
    }

    private Expression initializer(Expression e) {
        if (e == null || reassigned.contains(e.toString())) {
            return e;
        }
        return LocalTypes.findInitializer(e).map(Nodes::unwrap).orElse(e);
    }

    // Два одинаковых локальных имени внутри разных задач не обозначают один объект.
    private String key(Expression e) {
        return key(e, 0);
    }

    private String key(Expression e, int depth) {
        return memory.referencedBy(location(e, depth));
    }

    public String location(Expression e, int depth) {
        if (e == null || depth > 4) {
            return null;
        }
        e = Nodes.unwrap(e);
        if (e instanceof CastExpr cast) {
            return key(cast.getExpression(), depth + 1);
        }
        if (e instanceof MethodCallExpr call) {
            if (returnedObjects.containsKey(call)) {
                return returnedObjects.get(call);
            }
            if (call.getArguments().isEmpty() && call.getScope().isPresent()
                    && (call.getNameAsString().equals("readLock") || call.getNameAsString().equals("writeLock"))) {
                return TaskLocks.view(key(call.getScope().get(), depth + 1), call.getNameAsString().equals("writeLock"));
            }
        }
        if (e.isThisExpr()) {
            return receiver;
        }
        if (e.isClassExpr()) {
            return e.toString();
        }
        if (e instanceof NameExpr name) {
            Node declaration = LocalTypes.findDeclaration(e).orElse(null);
            if (declaration == null) {
                return null;
            }
            if (bindings.containsKey(declaration)) {
                return bindings.get(declaration);
            }
            if (declaration.getParentNode().orElse(null) instanceof FieldDeclaration field) {
                if (field.isFinal() && declaration instanceof VariableDeclarator v
                        && !v.getType().isPrimitiveType() && v.getInitializer().isPresent()) {
                    Expression initial = Nodes.unwrap(v.getInitializer().get());
                    if (initial.isNameExpr() || initial.isFieldAccessExpr()
                            || initial.isMethodCallExpr() && referenceSource(initial)) {
                        String alias = key(initial, depth + 1);
                        if (alias != null) {
                            return alias;
                        }
                    }
                }
                return receiver + "." + name;
            }
            if (declaration instanceof VariableDeclarator v && v.getType().isPrimitiveType()) {
                return local(v);
            }
            if (declaration instanceof VariableDeclarator v && ConstantValues.isReassigned(v)) {
                return local(v);
            }
            Expression init = initializer(e);
            if (init != e && (init.isNameExpr() || init.isThisExpr() || init.isFieldAccessExpr())) {
                String alias = key(init, depth + 1);
                if (alias != null) {
                    return alias;
                }
            }
            return local(declaration);
        }
        if (e instanceof FieldAccessExpr field) {
            String base = key(field.getScope(), depth + 1);
            return base == null ? null : base + "." + field.getNameAsString();
        }
        if (e instanceof ArrayAccessExpr array && array.getIndex().isIntegerLiteralExpr()) {
            String base = key(array.getName(), depth + 1);
            return base == null ? null : base + "[" + array.getIndex() + "]";
        }
        if (e instanceof MethodCallExpr c
                && (async.containsKey(c)
                        || startsTask(c.getNameAsString())
                        || c.getNameAsString().equals("allOf")
                        || c.getNameAsString().equals("anyOf"))) {
            return resultKey(c);
        }
        return null;
    }

    private String getKey(Expression e) {
        e = Nodes.unwrap(e);
        if (e instanceof CastExpr cast) {
            e = Nodes.unwrap(cast.getExpression());
        }
        if (e instanceof MethodCallExpr access) {
            if (ATOMIC_READS.contains(access.getNameAsString()) && access.getArguments().size() == 1) {
                String array = arrayCell(access, access.getScope().map(this::key).orElse(null));
                if (array != null) {
                    return array;
                }
            }
            String field = varHandle(access);
            if (field != null) {
                return field;
            }
        }
        if (e instanceof MethodCallExpr c
                && ATOMIC_READS.contains(c.getNameAsString())
                && c.getScope().isPresent()
                && LocalTypes.typeOf(c.getScope().get())
                        .filter(ATOMICS::contains)
                        .isPresent()) {
            String base = key(c.getScope().get());
            return base == null ? null : base + ".atomic";
        }
        return key(e);
    }

    public List<Snapshot> dependencies(Expression value, Lane lane) {
        Map<String, Snapshot> result = new LinkedHashMap<>();
        collectDependencies(value, lane, result);
        return List.copyOf(result.values());
    }

    public void collectDependencies(Expression value, Lane lane, Map<String, Snapshot> result) {
        if (value.isLambdaExpr() || value.isMethodReferenceExpr() || result.size() >= 32) {
            return;
        }
        if (value.isNameExpr()) {
            Node declaration = LocalTypes.findDeclaration(value).orElse(null);
            for (Snapshot snapshot : lane.snapshots.getOrDefault(declaration, List.of())) {
                result.putIfAbsent(snapshot.location(), snapshot);
            }
        }
        if (value.isFieldAccessExpr() || value.isNameExpr() || value.isArrayAccessExpr()
                || value instanceof MethodCallExpr call && ATOMIC_READS.contains(call.getNameAsString())) {
            String source = getKey(value);
            if (source != null && (source.contains(".") || source.contains("["))) {
                result.putIfAbsent(source, new Snapshot(source, lane.locks.snapshot()));
                if (source.endsWith(".atomic")) {
                    return;
                }
            }
        }
        for (Node child : value.getChildNodes()) {
            if (child instanceof Expression expression) {
                collectDependencies(expression, lane, result);
            }
        }
    }

    private boolean depends(Expression value, String name, Lane lane) {
        if (name == null || !name.contains(".") && !name.contains("[")) {
            return false;
        }
        for (Snapshot snapshot : lane.checked) {
            if (name.equals(snapshot.location())) {
                continuousLocks.put(edges.size(), lane.locks.continuousSince(snapshot.locks()));
                return true;
            }
        }
        for (Snapshot snapshot : dependencies(value, lane)) {
            if (name.equals(snapshot.location())) {
                continuousLocks.put(edges.size(), lane.locks.continuousSince(snapshot.locks()));
                return true;
            }
        }
        return false;
    }

    private boolean volatileField(Expression e) {
        if (e instanceof FieldAccessExpr field && !field.getScope().isThisExpr()) {
            return LocalTypes.typeOf(field.getScope())
                    .flatMap(classes::find)
                    .flatMap(t -> t.getFieldByName(field.getNameAsString()))
                    .filter(FieldDeclaration::isVolatile)
                    .isPresent();
        }
        return LocalTypes.findDeclaration(e)
                .flatMap(Node::getParentNode)
                .filter(p -> p instanceof FieldDeclaration f && f.isVolatile())
                .isPresent();
    }

    private void access(Expression e, String name, Lane lane, boolean write, boolean update, boolean signal) {
        if (name == null || !name.contains(".") && !name.contains("[") || edges.size() >= limit) {
            return;
        }
        boolean visible = name.endsWith(".atomic") || volatileField(e);
        events.add(new Access(
                step(lane),
                lane.id,
                name,
                e,
                lane.locks.names(),
                write,
                update,
                visible,
                signal && !TaskSignals.alreadyTrue(e),
                lane.guard,
                Map.copyOf(branches),
                lane.launches));
    }

    public void await(Lane lane, int end, MethodCallExpr wait) {
        int barrier = step(lane);
        if (end < 0 || barrier < 0) {
            return;
        }
        BlockStmt region = TaskSignals.successfulRegion(wait);
        if (lane.conditional == 0 && region == null) {
            edge(end, barrier);
        } else {
            guardedWaits.add(new GuardedWait(end, barrier, Map.copyOf(branches), region));
        }
    }

    private boolean ordered(Access a, Access b) {
        if (edges.get(a.index).get(b.index)) {
            return true;
        }
        for (TaskInterleavings.GuardedWait wait : guardedWaits) {
            if ((a.index == wait.completion || edges.get(a.index).get(wait.completion))
                    && edges.get(wait.barrier).get(b.index)
                    && (wait.region == null || Nodes.isInside(b.site, wait.region))
                    && wait.path.entrySet().stream()
                            .allMatch(e -> e.getValue().equals(b.branches.get(e.getKey()))
                                    || e.getValue().equals(a.branches.get(e.getKey())))) {
                return true;
            }
        }
        return false;
    }

    private boolean conflict(Access a, Access b) {
        boolean compound = a.write && b.write && (a.update || b.update);
        Set<String> first = compound ? continuousLocks.getOrDefault(a.index, a.locks) : a.locks;
        Set<String> second = compound ? continuousLocks.getOrDefault(b.index, b.locks) : b.locks;
        return a.task != b.task
                && (a.write || b.write)
                && a.key.equals(b.key)
                && !TaskLocks.excludeEachOther(first, second)
                && a.branches.entrySet().stream()
                        .noneMatch(entry -> Boolean.valueOf(!entry.getValue()).equals(b.branches.get(entry.getKey())))
                && !ordered(a, b)
                && !ordered(b, a);
    }

    private void check(List<Issue> out) {
        if (edges.size() >= limit) {
            AnalysisRun.limit(root, "Лимит событий графа задач");
        }
        if (tasks == 0) {
            return;
        }
        releases.forEach((key, signals) -> {
            if (signals.size() == latchCounts.get(key)) {
                waits.getOrDefault(key, List.of()).forEach(i -> signals.forEach(signal -> edge(signal, i)));
                for (GuardedWait success : successfulWaits.getOrDefault(key, List.of())) {
                    for (int signal : signals) {
                        if (signal >= 0 && success.barrier >= 0) {
                            guardedWaits.add(new GuardedWait(signal, success.barrier, success.path, success.region));
                        }
                    }
                }
            }
        });
        if (!closure()) {
            AnalysisRun.limit(root, "Цикл ожиданий задач");
            return;
        }
        Map<String, List<Access>> byLocation = new LinkedHashMap<>();
        for (Access a : events) {
            byLocation.computeIfAbsent(a.key, k -> new ArrayList<>()).add(a);
        }
        // Локальные данные, не покидающие задачу, исключаем из попарного сравнения.
        byLocation.values().removeIf(list -> list.stream().noneMatch(a -> a.task != list.getFirst().task));
        Set<String> seen = new HashSet<>();
        Set<Long> published = new HashSet<>();
        Map<String, Access> onlySignal = new HashMap<>();
        for (Entry<String, List<TaskInterleavings.Access>> group : byLocation.entrySet()) {
            List<TaskInterleavings.Access> writers =
                    group.getValue().stream().filter(Access::write).limit(2).toList();
            if (writers.size() == 1 && writers.getFirst().signal) {
                onlySignal.put(group.getKey(), writers.getFirst());
            }
        }
        Map<Integer, Map<String, Access>> latest = new HashMap<>();
        for (Access read : events) {
            if (!read.write && onlySignal.containsKey(read.key)) {
                latest.computeIfAbsent(read.task, k -> new HashMap<>()).put(read.key, read);
            }
            if (read.guard == null || read.write || read.visible) {
                continue;
            }
            Access signal = onlySignal.get(read.guard);
            Access flag = latest.getOrDefault(read.task, Map.of()).get(read.guard);
            if (signal == null || flag == null || flag.index >= read.index) {
                continue;
            }
            for (Access write : byLocation.getOrDefault(read.key, List.of())) {
                if (!write.write || !conflict(write, read)) {
                    continue;
                }
                if (signal.task != write.task
                        || signal.index <= write.index
                        || !signal.branches.equals(write.branches)) {
                    continue;
                }
                published.add(pair(read, write));
                published.add(pair(signal, flag));
                if (!(signal.visible && flag.visible) && conflict(signal, flag) && seen.add("flag" + signal.key)) {
                    out.add(new Issue(
                            Kind.PUBLICATION,
                            flag.site,
                            "Чтение "
                                    + read.site
                                    + " зависит от флага "
                                    + flag.site
                                    + " без гарантированного порядка между задачами",
                            List.of(write, signal, flag, read)));
                }
            }
        }
        for (List<TaskInterleavings.Access> group : byLocation.values()) {
            // Перестановка независимых событий не даёт нового свидетельства. Ищем одну
            // конфликтующую пару на ячейку, отдавая приоритет составному обновлению.
            Access a = null, b = null;
            boolean split = false;
            search:
            for (int i = 0; i < group.size(); i++) {
                for (int j = i + 1; j < group.size(); j++) {
                    TaskInterleavings.Access left = group.get(i);
                    TaskInterleavings.Access right = group.get(j);
                    boolean update = left.write && right.write && (left.update || right.update);
                    if (!update && (a != null || left.visible && right.visible)) {
                        continue;
                    }
                    if (!conflict(left, right) || published.contains(pair(left, right))) {
                        continue;
                    }
                    a = left;
                    b = right;
                    split = update;
                    if (split) {
                        break search;
                    }
                }
            }
            if (a == null) {
                continue;
            }
            Kind kind = split ? Kind.ATOMICITY : Kind.RACE;
            String detail = split
                    ? "Чтение и запись не составляют единую атомарную операцию"
                    : "Нет общего монитора или гарантированного порядка";
            out.add(new Issue(
                    kind,
                    b.site,
                    detail + " для " + b.site + " (другое обращение на строке "
                            + a.site.getBegin().map(p -> p.line).orElse(1) + ")",
                    List.of(a, b)));
        }
    }

    // В обратном топологическом порядке множества потомков уже вычислены.
    private boolean closure() {
        int[] incoming = new int[edges.size()];
        for (BitSet row : edges) {
            row.stream().forEach(i -> incoming[i]++);
        }
        ArrayList<Integer> order = new ArrayList<Integer>();
        for (int i = 0; i < incoming.length; i++) {
            if (incoming[i] == 0) {
                order.add(i);
            }
        }
        for (int p = 0; p < order.size(); p++) {
            edges.get(order.get(p)).stream().forEach(i -> {
                if (--incoming[i] == 0) {
                    order.add(i);
                }
            });
        }
        if (order.size() != edges.size()) {
            return false;
        }
        for (int node : order.reversed()) {
            BitSet row = edges.get(node);
            BitSet direct = (BitSet) row.clone();
            direct.stream().forEach(i -> row.or(edges.get(i)));
        }
        return true;
    }

    private static long pair(Access a, Access b) {
        return ((long) Math.min(a.index, b.index) << 32) | Math.max(a.index, b.index);
    }
}
