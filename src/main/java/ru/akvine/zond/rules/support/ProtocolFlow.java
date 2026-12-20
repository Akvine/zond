package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import ru.akvine.zond.models.AnalysisRun;

/** Один факт описывает один ресурс. На границе вызова отождествляются фактические и формальные
 * аргументы. Сводка зависит от входного состояния и возвращается только на соответствующий вызов. */
public final class ProtocolFlow {
    public enum Kind {
        INVALID_TRANSACTION_TRANSITION,
        INVALID_REACTIVE_DEMAND,
        WORKER_THREAD_LOCAL_LEAK,
        PREMATURE_SUBTASK_RESULT
    }

    private enum Phase {
        UNKNOWN,
        OPEN,
        ROLLBACK_ONLY,
        FINISHED,
        SET,
        FORKED,
        JOINED
    }

    private record Fact(Phase phase, MethodCallExpr origin) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Fact value && value.phase == phase && value.origin == origin;
        }

        @Override
        public int hashCode() {
            return 31 * phase.hashCode() + System.identityHashCode(origin);
        }
    }

    private record Key(Fact input, Set<Integer> parameters) {}

    private static final Fact UNKNOWN = new Fact(Phase.UNKNOWN, null);
    private static final Set<String> TX = Set.of("EntityTransaction", "UserTransaction", "KafkaProducer");
    private static final Set<String> LOCAL = Set.of("ThreadLocal", "InheritableThreadLocal");
    private final Review scan;
    private final Kind kind;
    private final Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Node> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private final IdentityHashMap<BlockStmt, Map<Key, Set<Fact>>> table = new IdentityHashMap<>();
    private Set<MethodDeclaration> threadLocalWriters = Set.of();
    private Node subject;
    private int budget;
    private boolean incomplete;

    private ProtocolFlow(Review scan, Kind kind) {
        this.scan = scan;
        this.kind = kind;
    }

    public static void inspect(Review scan, Kind kind) {
        ProtocolFlow flow = new ProtocolFlow(scan, kind);
        switch (kind) {
            case INVALID_REACTIVE_DEMAND -> scan.calls("request")
                    .filter(c -> c.getArguments().size() == 1
                            && Set.of("Subscription", "Flow.Subscription").contains(receiverType(c)))
                    .forEach(c -> {
                        Expression arg = Nodes.unwrap(c.getArgument(0));
                        Long n = ConstantOperations.number(arg);
                        if (n != null ? n <= 0 : nonPositive(arg)) {
                            scan.report(c, "Subscription.request требует строго положительное число элементов");
                        }
                    });
            case INVALID_TRANSACTION_TRANSITION -> flow.resources(
                    "begin",
                    "commit",
                    "rollback",
                    "setRollbackOnly",
                    "beginTransaction",
                    "commitTransaction",
                    "abortTransaction",
                    "sendOffsetsToTransaction");
            case PREMATURE_SUBTASK_RESULT -> flow.resources("fork");
            case WORKER_THREAD_LOCAL_LEAK -> {
                if (!flow.indexThreadLocalWrites()) {
                    return;
                }
                scan.methods()
                        .filter(flow.threadLocalWriters::contains)
                        .filter(TransactionScopes::isAsync)
                        .flatMap(m -> m.getBody().stream())
                        .forEach(flow::worker);
                scan.calls("execute", "submit", "runAsync", "supplyAsync", "thenApplyAsync", "thenRunAsync")
                        .filter(Evidence::asyncCall)
                        .forEach(task -> {
                            if (task.getArguments().isEmpty()) {
                                return;
                            }
                            Expression arg = task.getArgument(0);
                            if (arg instanceof LambdaExpr l) {
                                if (l.getBody() instanceof BlockStmt b) {
                                    flow.worker(b);
                                } else if (l.getExpressionBody().orElse(null) instanceof MethodCallExpr c) {
                                    if (threadLocalWrite(c)) {
                                        flow.issue(c, c, "Задача оставляет значение ThreadLocal в рабочем потоке");
                                    } else {
                                        target(scan, c)
                                                .filter(flow.threadLocalWriters::contains)
                                                .flatMap(MethodDeclaration::getBody)
                                                .ifPresent(flow::worker);
                                    }
                                }
                            }
                        });
            }
        }
    }

    private static boolean nonPositive(Expression arg) {
        if (!(arg instanceof NameExpr)
                || !(LocalTypes.findDeclaration(arg).orElse(null) instanceof Parameter param)
                || !Set.of("int", "long").contains(param.getTypeAsString())
                || ConstantValues.isReassigned(param)) {
            return false;
        }
        for (Node node = arg; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr || node instanceof MethodDeclaration) {
                break;
            }
            if (!(node instanceof IfStmt branch)
                    || !(Nodes.unwrap(branch.getCondition()) instanceof BinaryExpr test)
                    || LocalTypes.findDeclaration(test.getLeft()).orElse(null) != param) {
                continue;
            }
            boolean yes = Nodes.isInside(arg, branch.getThenStmt());
            if (!yes
                    && branch.getElseStmt()
                            .filter(other -> Nodes.isInside(arg, other))
                            .isEmpty()) {
                continue;
            }
            Long n = ConstantOperations.number(test.getRight());
            if (n == null) {
                continue;
            }
            boolean invalid =
                    switch (test.getOperator()) {
                        case LESS -> yes && n <= 1;
                        case LESS_EQUALS, EQUALS -> yes && n <= 0;
                        case GREATER_EQUALS -> !yes && n <= 1;
                        case GREATER, NOT_EQUALS -> !yes && n <= 0;
                        default -> false;
                    };
            if (invalid) {
                return true;
            }
        }
        return false;
    }

    private void resources(String... names) {
        Map<BlockStmt, Set<Node>> roots = new IdentityHashMap<>();
        scan.calls(names).forEach(c -> {
            Node id = c.getScope().map(this::identity).orElse(null);
            if (id == null) {
                return;
            }
            if (kind == Kind.INVALID_TRANSACTION_TRANSITION
                    && !TX.contains(receiverType(c))
                    && c.getScope().filter(this::transactionHandle).isEmpty()) {
                return;
            }
            if (kind == Kind.PREMATURE_SUBTASK_RESULT && !structured(c, id)) {
                return;
            }
            BlockStmt body = method(c).flatMap(MethodDeclaration::getBody).orElse(null);
            if (body == null || c.findAncestor(LambdaExpr.class).isPresent()) {
                return;
            }
            if (roots.computeIfAbsent(body, b -> Collections.newSetFromMap(new IdentityHashMap<>()))
                    .add(id)) {
                analyze(id, body);
            }
        });
    }

    public static boolean structured(MethodCallExpr c, Node id) {
        if (receiverType(c).startsWith("StructuredTaskScope")) {
            return true;
        }
        if (!(id instanceof VariableDeclarator v)) {
            return false;
        }
        return v.getTypeAsString().startsWith("StructuredTaskScope")
                || v.getInitializer()
                        .filter(e -> e instanceof ObjectCreationExpr o
                                        && o.getTypeAsString().startsWith("StructuredTaskScope")
                                || e instanceof MethodCallExpr m
                                        && named(m, "open")
                                        && receiver(m).equals("StructuredTaskScope"))
                        .isPresent();
    }

    // Утечка требует хотя бы одного set(). Ищем его в общем индексе вызовов до обхода задач,
    // чтобы не расходовать бюджет на DTO и сервисы, из которых запись недостижима. Для самой
    // проверки протокола не отсекаем методы: remove() может быть в отдельном помощнике.
    private boolean indexThreadLocalWrites() {
        List<MethodCallExpr> writes = scan.calls("set").filter(ProtocolFlow::threadLocalWrite).toList();
        if (writes.isEmpty()) {
            return false;
        }
        Set<MethodDeclaration> methods = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodCallExpr write : writes) {
            method(write).filter(owner -> !Nodes.isInNestedScope(write, owner)).ifPresent(methods::add);
        }
        if (!methods.isEmpty()) {
            threadLocalWriters = scan.graph().callersReaching(methods);
        }
        // Записи в теле лямбды обрабатываются при обходе точки запуска задачи, в том числе
        // в конструкторе и инициализаторе поля, где нет окружающего MethodDeclaration.
        return true;
    }

    private static boolean threadLocalWrite(MethodCallExpr call) {
        return named(call, "set") && call.getArguments().size() == 1 && LOCAL.contains(receiverType(call));
    }

    private void worker(BlockStmt body) {
        Set<Node> resources = Collections.newSetFromMap(new IdentityHashMap<>());
        budget = 64;
        collectWorkers(body, 0, Collections.newSetFromMap(new IdentityHashMap<>()), Map.of(), resources);
        for (Node id : resources) {
            analyze(id, body);
        }
    }

    private void collectWorkers(
            BlockStmt body, int depth, Set<Node> seen, Map<Node, Node> parameters, Set<Node> resources) {
        if (depth > 4 || --budget < 0) {
            AnalysisRun.limit(body, "Поиск ThreadLocal в вызываемых методах");
            return;
        }
        if (!seen.add(body)) {
            return;
        }
        for (MethodCallExpr c : body.findAll(MethodCallExpr.class)) {
            if (Nodes.isInNestedScope(c, body)) {
                continue;
            }
            if (threadLocalWrite(c)) {
                c.getScope().map(this::identity).ifPresent(id -> resources.add(parameters.getOrDefault(id, id)));
                continue;
            }
            MethodDeclaration m = target(scan, c).orElse(null);
            if (m == null
                    || !threadLocalWriters.contains(m)
                    || TransactionScopes.isAsync(m)
                    || m.getBody().isEmpty()
                    || m.getParameters().size() != c.getArguments().size()) {
                continue;
            }
            IdentityHashMap<Node, Node> actuals = new IdentityHashMap<Node, Node>();
            for (int i = 0; i < c.getArguments().size(); i++) {
                Node id = identity(c.getArgument(i));
                if (id != null) {
                    actuals.put(m.getParameter(i), parameters.getOrDefault(id, id));
                }
            }
            collectWorkers(m.getBody().get(), depth + 1, seen, actuals, resources);
        }
        seen.remove(body);
    }

    private boolean transactionHandle(Expression e) {
        Expression source = LocalTypes.findInitializer(e).orElse(e);
        return source instanceof MethodCallExpr c && named(c, "getTransaction") && entityManager(c);
    }

    private Node identity(Expression e) {
        if (kind == Kind.INVALID_TRANSACTION_TRANSITION && transactionHandle(e)) {
            MethodCallExpr get = LocalTypes.findInitializer(e).orElse(e).asMethodCallExpr();
            return get.getScope().flatMap(LocalTypes::findDeclaration).orElse(null);
        }
        Node id = LocalTypes.findDeclaration(e).orElse(null);
        for (int i = 0; i < 5 && id instanceof VariableDeclarator v; i++) {
            Expression init = v.getInitializer().orElse(null);
            if (!(init instanceof NameExpr || init instanceof FieldAccessExpr)) {
                break;
            }
            Node next = LocalTypes.findDeclaration(init).orElse(null);
            if (next == null || next == id) {
                break;
            }
            id = next;
        }
        return id;
    }

    private void analyze(Node id, BlockStmt root) {
        subject = id;
        budget = 256;
        incomplete = false;
        table.clear();
        Set<ProtocolFlow.Fact> result = summary(root, UNKNOWN, Set.of(), null);
        if (!incomplete && kind == Kind.WORKER_THREAD_LOCAL_LEAK) {
            for (ProtocolFlow.Fact fact : result) {
                if (fact.phase == Phase.SET) {
                    issue(fact.origin, fact.origin, "Есть выход из задачи без remove() для " + receiver(fact.origin));
                }
            }
        }
    }

    private Set<Fact> summary(BlockStmt body, Fact input, Set<Integer> params, MethodDeclaration callee) {
        Map<ProtocolFlow.Key, Set<ProtocolFlow.Fact>> row = table.computeIfAbsent(body, b -> new HashMap<>());
        ProtocolFlow.Key key = new Key(input, params);
        if (row.containsKey(key)) {
            return row.get(key);
        }
        if (--budget < 0 || active.size() >= 8 || !active.add(body)) {
            AnalysisRun.limit(body, "Межпроцедурный анализ протокола");
            incomplete = true;
            return Set.of(UNKNOWN);
        }
        try {
            Set<Node> aliases = Collections.newSetFromMap(new IdentityHashMap<>());
            aliases.add(subject);
            if (callee != null) {
                for (int position : params) {
                    aliases.add(callee.getParameter(position));
                }
            }
            LambdaExpr lambda = body.findAncestor(LambdaExpr.class).orElse(null);
            Optional<Set<ProtocolFlow.Fact>> result = MethodIR.of(body)
                    .propagate(
                            input,
                            (instruction, state) -> {
                                Set<Fact> facts = Set.of(state);
                                if (instruction.node() instanceof AssignExpr a
                                        && aliases.contains(identity(a.getTarget()))) {
                                    return Set.of(UNKNOWN);
                                }
                                if (instruction.calls().isEmpty()) {
                                    return facts;
                                }
                                ArrayList<MethodCallExpr> calls = new ArrayList<>(instruction.calls());
                                calls.sort(Comparator.comparing(
                                        c -> c.getEnd().orElse(com.github.javaparser.Position.HOME)));
                                for (MethodCallExpr c : calls) {
                                    if (c.findAncestor(LambdaExpr.class).orElse(null) != lambda
                                            || c.findAncestor(ConditionalExpr.class)
                                                    .isPresent()) {
                                        continue;
                                    }
                                    Set<Fact> next = new LinkedHashSet<>();
                                    for (Fact fact : facts) {
                                        next.addAll(step(c, fact, aliases));
                                    }
                                    facts = next;
                                }
                                return facts;
                            },
                            (condition, fact, truth) -> feasible(condition, fact, truth, aliases));
            if (result.isEmpty()) {
                incomplete = true;
            }
            Set<ProtocolFlow.Fact> output = result.orElse(Set.of(UNKNOWN));
            row.put(key, output);
            return output;
        } finally {
            active.remove(body);
        }
    }

    private boolean feasible(Expression condition, Fact fact, boolean truth, Set<Node> aliases) {
        if (kind != Kind.INVALID_TRANSACTION_TRANSITION || fact.phase == Phase.UNKNOWN) {
            return true;
        }
        Expression value = Nodes.unwrap(condition);
        if (value instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return feasible(u.getExpression(), fact, !truth, aliases);
        }
        if (!(value instanceof MethodCallExpr call)
                || !call.getArguments().isEmpty()
                || call.getScope().map(this::identity).filter(aliases::contains).isEmpty()) {
            return true;
        }
        if (named(call, "isActive")) {
            return truth == (fact.phase == Phase.OPEN || fact.phase == Phase.ROLLBACK_ONLY);
        }
        return !named(call, "getRollbackOnly") || fact.phase != Phase.ROLLBACK_ONLY || truth;
    }

    private Set<Fact> step(MethodCallExpr c, Fact fact, Set<Node> aliases) {
        Expression scope = c.getScope().orElse(null);
        Node id = scope == null ? null : identity(scope);
        if (kind == Kind.PREMATURE_SUBTASK_RESULT
                && fact.phase == Phase.FORKED
                && named(c, "get", "resultNow")
                && id instanceof VariableDeclarator sub
                && sub.getInitializer().orElse(null) == fact.origin
                && c.findAncestor(IfStmt.class, b -> b.getCondition()
                                .findFirst(MethodCallExpr.class, t -> named(t, "state") && sameReceiver(c, t))
                                .isPresent())
                        .isEmpty()) {
            issue(c, fact.origin, "Чтение " + receiver(c) + " достижимо до join() области задач");
        }
        if (aliases.contains(id)) {
            if (kind == Kind.WORKER_THREAD_LOCAL_LEAK) {
                if (named(c, "set")) {
                    return Set.of(new Fact(Phase.SET, c));
                }
                if (named(c, "remove")) {
                    return Set.of(UNKNOWN);
                }
            }
            if (kind == Kind.PREMATURE_SUBTASK_RESULT) {
                if (named(c, "fork")) {
                    if (fact.phase == Phase.FORKED) {
                        return Set.of(fact, new Fact(Phase.FORKED, c));
                    }
                    return Set.of(new Fact(Phase.FORKED, c));
                }
                if (named(c, "join", "joinUntil")) {
                    return Set.of(new Fact(Phase.JOINED, c));
                }
            }
            if (kind == Kind.INVALID_TRANSACTION_TRANSITION) {
                if (named(c, "begin", "beginTransaction")) {
                    if (fact.phase == Phase.OPEN || fact.phase == Phase.ROLLBACK_ONLY) {
                        issue(c, fact.origin, "Повторное начало активной транзакции");
                    }
                    return Set.of(new Fact(Phase.OPEN, c));
                }
                if (named(
                        c,
                        "setRollbackOnly",
                        "sendOffsetsToTransaction",
                        "commit",
                        "commitTransaction",
                        "rollback",
                        "abortTransaction")) {
                    if (fact.phase == Phase.FINISHED) {
                        issue(c, fact.origin, "Транзакция уже завершена, нового begin нет");
                    }
                    if (fact.phase == Phase.ROLLBACK_ONLY && named(c, "commit")) {
                        issue(c, fact.origin, "При commit транзакция с признаком rollback-only будет отменена");
                    }
                    if (named(c, "setRollbackOnly")) {
                        return Set.of(new Fact(Phase.ROLLBACK_ONLY, c));
                    }
                    if (!named(c, "sendOffsetsToTransaction")) {
                        return Set.of(new Fact(Phase.FINISHED, c));
                    }
                }
            }
        }
        MethodDeclaration target = target(scan, c).orElse(null);
        if (target != null
                && target.getBody().isPresent()
                && !TransactionScopes.isAsync(target)
                && target.getParameters().size() == c.getArguments().size()) {
            Set<Integer> args = new HashSet<>();
            for (int i = 0; i < c.getArguments().size(); i++) {
                if (aliases.contains(identity(c.getArgument(i)))) {
                    args.add(i);
                }
            }
            boolean field = subject.getParentNode().orElse(null) instanceof FieldDeclaration;
            if (!args.isEmpty()
                    || field
                            && (TransactionScopes.selfCall(c)
                                    || ((FieldDeclaration)
                                                    subject.getParentNode().get())
                                            .isStatic())) {
                return summary(target.getBody().get(), fact, Set.copyOf(args), target);
            }
        } else if (c.getArguments().stream().anyMatch(a -> aliases.contains(identity(a)))) {
            return Set.of(UNKNOWN);
        }
        return Set.of(fact);
    }

    private void issue(Node site, Node origin, String message) {
        if (!reported.add(site)) {
            return;
        }
        if (scan.explainPaths() && origin != site) {
            scan.report(
                    site, message, List.of(scan.step(origin, "изменение состояния", 0), scan.step(site, message, 0)));
        } else {
            scan.report(site, message);
        }
    }
}
