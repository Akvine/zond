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

    private record GuardedWait(int completion, int barrier, Map<Integer, Boolean> path) {}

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
    private final Set<MethodCallExpr> launches = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Node, String> locals = new IdentityHashMap<>();
    private final Set<String> reassigned = new HashSet<>();
    private final Map<Integer, Boolean> branches = new HashMap<>();
    private final Map<Node, Integer> predicates = new IdentityHashMap<>();
    private final List<GuardedWait> guardedWaits = new ArrayList<>();
    private final Map<String, List<Integer>> scopeEnds = new HashMap<>();
    private final Map<Node, String> bindings = new IdentityHashMap<>();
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
        final Set<String> locks = new HashSet<>();
        final Map<String, String> snapshots = new HashMap<>();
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
        String monitor = method.isStatic() ? owner.getNameAsString() + ".class" : receiver;
        boolean acquired = method.isSynchronized() && lane.locks.add(monitor);
        lane.depth++;
        visit(method.getBody().get(), lane);
        lane.depth--;
        if (acquired) {
            lane.locks.remove(monitor);
        }
    }

    private void helper(String name, List<Expression> args, Lane lane) {
        List<MethodDeclaration> methods = owner.getMethodsByName(name).stream()
                .filter(m -> m.getParameters().size() == args.size())
                .toList();
        if (methods.size() != 1 || lane.depth >= 6) {
            return;
        }
        IdentityHashMap<Node, String> saved = new IdentityHashMap<>(bindings);
        bind(methods.getFirst(), args);
        visitMethod(methods.getFirst(), lane);
        bindings.clear();
        bindings.putAll(saved);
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
            String lock = key(s.getExpression());
            boolean acquired = lock != null && lane.locks.add(lock);
            visit(s.getBody(), lane);
            if (acquired) {
                lane.locks.remove(lock);
            }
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
            visit(branch.getCondition(), lane);
            String prev = lane.guard;
            lane.guard = getKey(branch.getCondition());
            int test = predicate(branch.getCondition());
            int id = Math.abs(test);
            Boolean outer = branches.put(id, test > 0);
            lane.conditional++;
            if (outer == null || outer == (test > 0)) {
                visit(branch.getThenStmt(), lane);
            }
            branches.put(id, test < 0);
            lane.guard = prev;
            if (outer == null || outer == (test < 0)) {
                branch.getElseStmt().ifPresent(s -> visit(s, lane));
            }
            lane.conditional--;
            if (outer == null) {
                branches.remove(id);
            } else {
                branches.put(id, outer);
            }
        } else if (node instanceof AssignExpr a) {
            visit(a.getValue(), lane);
            String name = key(a.getTarget());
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
        } else if (node instanceof UnaryExpr u
                && (u.isPostfix()
                        || u.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT
                        || u.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT)) {
            Expression target = u.getExpression();
            access(target, key(target), lane, true, true, false);
        } else if (node instanceof VariableDeclarator v && v.getInitializer().isPresent()) {
            Expression init = v.getInitializer().get();
            visit(init, lane);
            if (lane.id != 0 && fresh(init)) {
                bindings.put(v, local(v) + "@" + lane.id);
            }
            String source = getKey(init);
            if (source != null && !reassigned.contains(v.getNameAsString()) && !ConstantValues.isReassigned(v)) {
                lane.snapshots.put(v.getNameAsString(), source);
            }
        } else if (node instanceof MethodCallExpr call) {
            call(call, lane);
        } else if (node instanceof FieldAccessExpr || node instanceof NameExpr || node instanceof ArrayAccessExpr) {
            Expression e = (Expression) node;
            access(e, key(e), lane, false, false, false);
        } else {
            for (Node child : node.getChildNodes()) {
                visit(child, lane);
            }
        }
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
                }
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
                String result = method.equals("start") ? handle : resultKey(call);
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
        if (handle != null && call.getArguments().isEmpty() && (method.equals("join") || method.equals("get"))) {
            if (ends.containsKey(handle)) {
                await(lane, ends.get(handle));
            }
            if (method.equals("join")) {
                for (int end : scopeEnds.getOrDefault(handle, List.of())) {
                    await(lane, end);
                }
            }
        }
        if (handle != null && call.getArguments().isEmpty() && lane.conditional == 0) {
            switch (method) {
                case "lock", "lockInterruptibly" -> lane.locks.add("lock:" + handle);
                case "unlock" -> lane.locks.remove("lock:" + handle);
                case "countDown", "await" -> {
                    if (initializer(scope) instanceof ObjectCreationExpr c
                            && c.getType().getNameAsString().equals("CountDownLatch")
                            && c.getArguments().size() == 1
                            && c.getArgument(0).isIntegerLiteralExpr()) {
                        int count = c.getArgument(0)
                                .asIntegerLiteralExpr()
                                .asNumber()
                                .intValue();
                        if (count > 0) {
                            latchCounts.put(handle, count);
                            (method.equals("await") ? waits : releases)
                                    .computeIfAbsent(handle, k -> new ArrayList<>())
                                    .add(step(lane));
                        }
                    }
                }
            }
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
            boolean signal = writeAtomic && call.getArgument(0) instanceof BooleanLiteralExpr flag && flag.getValue();
            if (edges.size() < limit) {
                events.add(new Access(
                        step(lane),
                        lane.id,
                        memory,
                        call,
                        Set.copyOf(lane.locks),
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
                && LocalTypes.typeOf(scope).filter(ATOMICS::contains).isPresent()
                && Set.of(
                                "compareAndSet",
                                "compareAndExchange",
                                "incrementAndGet",
                                "decrementAndGet",
                                "getAndAdd",
                                "addAndGet",
                                "getAndIncrement",
                                "updateAndGet",
                                "getAndSet")
                        .contains(method)) {
            access(scope, handle + ".atomic", lane, true, false, false);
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
                        Set.copyOf(lane.locks),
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
            helper(method, call.getArguments(), lane);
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
                bindings.clear();
                bindings.putAll(saved);
                receiver = before;
                owner = previous;
            }
        }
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
        visitMethod(method, worker);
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
        Lane worker = new Lane(++tasks, caller, call);
        worker.previous = step(caller);
        int start = step(worker);
        connectPredecessors(call, scope, trigger, start);
        int executorIndex = trigger.actionIndex() + 1;
        Expression executor = call.getNameAsString().endsWith("Async")
                ? (call.getArguments().size() == executorIndex + 1 ? call.getArgument(executorIndex) : null)
                : scope;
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
            worker.locks.add("executor:" + pool);
        }
        if (fifo) {
            edge(serial.get(queue), start);
        }
        IdentityHashMap<Node, String> saved = new IdentityHashMap<>(bindings);
        if (work instanceof LambdaExpr lambda) {
            visit(lambda.getBody(), worker);
        }
        if (work instanceof MethodReferenceExpr ref && ref.getScope().isThisExpr()) {
            helper(ref.getIdentifier(), List.of(), worker);
        }
        if (call.getNameAsString().startsWith("thenCompose") && work instanceof LambdaExpr lambda) {
            composedStage(lambda).map(this::key).map(ends::get).ifPresent(end -> edge(end, step(worker)));
        }
        bindings.clear();
        bindings.putAll(saved);
        if (result != null) {
            ends.put(result, worker.previous);
        }
        if (fifo) {
            serial.put(queue, worker.previous);
        }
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
        if (e == null || depth > 4) {
            return null;
        }
        e = Nodes.unwrap(e);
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
            if (declaration.getParentNode().orElse(null) instanceof FieldDeclaration) {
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

    private boolean depends(Expression value, String name, Lane lane) {
        return name != null
                && value.findFirst(
                                Expression.class,
                                e -> name.equals(getKey(e))
                                        || e.isNameExpr() && name.equals(lane.snapshots.get(e.toString())))
                        .isPresent();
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
                Set.copyOf(lane.locks),
                write,
                update,
                visible,
                signal,
                lane.guard,
                Map.copyOf(branches),
                lane.launches));
    }

    private void await(Lane lane, int end) {
        int barrier = step(lane);
        if (end < 0 || barrier < 0) {
            return;
        }
        if (lane.conditional == 0) {
            edge(end, barrier);
        } else {
            guardedWaits.add(new GuardedWait(end, barrier, Map.copyOf(branches)));
        }
    }

    private boolean ordered(Access a, Access b) {
        if (edges.get(a.index).get(b.index)) {
            return true;
        }
        for (TaskInterleavings.GuardedWait wait : guardedWaits) {
            if ((a.index == wait.completion || edges.get(a.index).get(wait.completion))
                    && edges.get(wait.barrier).get(b.index)
                    && wait.path.entrySet().stream()
                            .allMatch(e -> e.getValue().equals(b.branches.get(e.getKey()))
                                    || e.getValue().equals(a.branches.get(e.getKey())))) {
                return true;
            }
        }
        return false;
    }

    private boolean conflict(Access a, Access b) {
        return a.task != b.task
                && (a.write || b.write)
                && a.key.equals(b.key)
                && Collections.disjoint(a.locks, b.locks)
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
