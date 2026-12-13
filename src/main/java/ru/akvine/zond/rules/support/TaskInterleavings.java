package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.*;

/** Локальный граф событий. Рёбра задают порядок выполнения, множества блокировок — взаимное исключение. */
public final class TaskInterleavings {
    public enum Kind { RACE, ATOMICITY, PUBLICATION }
    private record Issue(Kind kind, Node site, String message) { }
    private record Access(int index, int task, String key, Node site, Set<String> locks, boolean write,
                          boolean update, boolean visible, boolean signal, String guard, Map<Integer,Boolean> branches) { }
    private static final Set<String> START = Set.of("start", "startVirtualThread", "execute", "submit",
            "runAsync", "supplyAsync", "thenRunAsync", "thenApplyAsync", "thenAcceptAsync");
    private static final Set<String> EXECUTORS = Set.of("Executor", "ExecutorService", "ThreadPoolExecutor",
            "ScheduledExecutorService", "ForkJoinPool", "TaskExecutor", "AsyncTaskExecutor", "ThreadPoolTaskExecutor");
    private static final Set<String> ATOMICS = Set.of("AtomicInteger", "AtomicLong", "AtomicBoolean", "AtomicReference");
    private static final PerSources<List<Issue>> CACHE = new PerSources<>();
    private static final int LIMIT = 256;
    private final List<BitSet> edges = new ArrayList<>();
    private final List<Access> events = new ArrayList<>();
    private final Map<String,Integer> ends = new HashMap<>(), serial = new HashMap<>();
    private final Map<String,List<Integer>> releases = new HashMap<>(), waits = new HashMap<>();
    private final Map<Node,String> locals = new IdentityHashMap<>();
    private final Set<String> reassigned = new HashSet<>();
    private final Map<Integer,Boolean> branches = new HashMap<>();
    private final Map<Node,String> bindings = new IdentityHashMap<>();
    private final Map<MethodCallExpr,MethodDeclaration> async;
    private final ProjectClasses classes;
    private TypeDeclaration<?> owner;
    private String receiver = "this";
    private int nextBranch;
    private int tasks;

    public static void inspect(Review scan, Kind kind) {
        var issues = CACHE.get(scan.context().sources(), files -> {
            List<Issue> result = new ArrayList<>();
            var async = new IdentityHashMap<MethodCallExpr, MethodDeclaration>();
            scan.methods().filter(m -> !m.isFinal() && m.getBody().isPresent() && TransactionScopes.isAsync(m)
                    && m.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration c && SpringBeans.isBean(c))
                    .forEach(m -> scan.graph().callsTo(m).forEach(call -> {
                        if (TransactionScopes.throughProxy(call.site(),m) && scan.graph().targetsOf(call.site()).size()==1)
                            async.put(call.site(),m);
                    }));
            scan.methods().filter(m -> m.getBody().isPresent() && m.getParentNode().orElse(null) instanceof TypeDeclaration<?>
                    && m.findFirst(MethodCallExpr.class, c -> async.containsKey(c) || START.contains(c.getNameAsString())).isPresent())
                    .forEach(m -> new TaskInterleavings(m,async,scan.classes()).check(result));
            return List.copyOf(result);
        });
        issues.stream().filter(i -> i.kind == kind).forEach(i -> scan.report(i.site,i.message));
    }

    private static final class Lane {
        final int id;
        int previous = -1;
        final Set<String> locks = new HashSet<>();
        final Map<String,String> snapshots = new HashMap<>();
        String guard;
        int conditional;
        int depth;
        Lane(int id) { this.id = id; }
    }

    private TaskInterleavings(MethodDeclaration method, Map<MethodCallExpr,MethodDeclaration> async, ProjectClasses classes) {
        this.classes = classes;
        this.async = async;
        owner = (TypeDeclaration<?>) method.getParentNode().orElseThrow();
        method.findAll(AssignExpr.class).forEach(a -> reassigned.add(a.getTarget().toString()));
        visitMethod(method,new Lane(0));
    }

    private int step(Lane lane) {
        if (edges.size() >= LIMIT) return -1;
        int i = edges.size();
        edges.add(new BitSet());
        edge(lane.previous,i);
        lane.previous = i;
        return i;
    }

    private void edge(Integer from, int to) {
        if (from != null && from >= 0 && to >= 0) edges.get(from).set(to);
    }

    private void visitMethod(MethodDeclaration method, Lane lane) {
        if (lane.depth >= 3 || method.getBody().isEmpty()) return;
        String monitor = method.isStatic() ? owner.getNameAsString()+".class" : receiver;
        boolean acquired = method.isSynchronized() && lane.locks.add(monitor);
        lane.depth++;
        visit(method.getBody().get(), lane);
        lane.depth--;
        if (acquired) lane.locks.remove(monitor);
    }

    private void helper(String name, Lane lane) {
        var methods = owner.getMethodsByName(name);
        if (methods.size() == 1 && methods.getFirst().getParameters().isEmpty()) visitMethod(methods.getFirst(),lane);
    }

    private void visit(Node node, Lane lane) {
        if (edges.size() >= LIMIT || node instanceof LambdaExpr || node instanceof MethodReferenceExpr
                || node instanceof BodyDeclaration<?> && !(node instanceof VariableDeclarator)) return;
        if (node instanceof SynchronizedStmt s) {
            String lock = key(s.getExpression());
            boolean acquired = lock != null && lane.locks.add(lock);
            visit(s.getBody(),lane);
            if (acquired) lane.locks.remove(lock);
        } else if (node instanceof IfStmt branch) {
            visit(branch.getCondition(),lane);
            String prev = lane.guard;
            lane.guard = key(branch.getCondition());
            int id = ++nextBranch;
            branches.put(id,true);
            lane.conditional++;
            visit(branch.getThenStmt(),lane);
            branches.put(id,false);
            lane.guard = prev;
            branch.getElseStmt().ifPresent(s -> visit(s,lane));
            lane.conditional--;
            branches.remove(id);
        } else if (node instanceof AssignExpr a) {
            visit(a.getValue(),lane);
            String name = key(a.getTarget());
            boolean update = a.getOperator()!=AssignExpr.Operator.ASSIGN || depends(a.getValue(),name,lane);
            access(a.getTarget(),name,lane,true,update,a.getValue().isBooleanLiteralExpr()
                    && a.getValue().asBooleanLiteralExpr().getValue());
        } else if (node instanceof UnaryExpr u && (u.isPostfix()
                || u.getOperator()==UnaryExpr.Operator.PREFIX_INCREMENT
                || u.getOperator()==UnaryExpr.Operator.PREFIX_DECREMENT)) {
            Expression target = u.getExpression();
            access(target,key(target),lane,true,true,false);
        } else if (node instanceof VariableDeclarator v && v.getInitializer().isPresent()) {
            Expression init = v.getInitializer().get();
            visit(init,lane);
            if (lane.id != 0 && (init.isObjectCreationExpr() || init.isArrayCreationExpr()))
                bindings.put(v,local(v)+"@"+lane.id);
            String source = getKey(init);
            if (source != null && !reassigned.contains(v.getNameAsString())) lane.snapshots.put(v.getNameAsString(),source);
        } else if (node instanceof MethodCallExpr call) {
            call(call,lane);
        } else if (node instanceof FieldAccessExpr || node instanceof NameExpr || node instanceof ArrayAccessExpr) {
            Expression e = (Expression) node;
            access(e,key(e),lane,false,false,false);
        } else {
            for (Node child : node.getChildNodes()) visit(child,lane);
        }
    }

    private void call(MethodCallExpr call, Lane lane) {
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        String method = call.getNameAsString();
        if (scope != null && !scope.isThisExpr()) visit(scope,lane);
        String handle = key(scope);
        if (lane.id == 0 && handle != null && async.containsKey(call)) {
            launchAsync(call,async.get(call),handle,lane);
            return;
        }
        if (START.contains(method) && lane.id == 0) {
            Expression work = null;
            if (method.equals("start") && scope != null && call.getArguments().isEmpty()) {
                Expression source = initializer(scope);
                if (source instanceof ObjectCreationExpr ctor && ctor.getType().getNameAsString().equals("Thread")
                        && !ctor.getArguments().isEmpty()) work = ctor.getArgument(0);
            } else if (!method.equals("start") && !call.getArguments().isEmpty() && scope != null) {
                boolean executor = method.equals("submit") || method.equals("execute");
                boolean supported = executor ? LocalTypes.typeOf(scope).filter(EXECUTORS::contains).isPresent()
                        || initializer(scope) instanceof MethodCallExpr factory && factory.getScope()
                        .filter(s -> s.toString().endsWith("Executors")).isPresent()
                        : method.startsWith("then") ? ends.containsKey(handle)
                        : method.equals("startVirtualThread") ? scope.toString().equals("Thread")
                        : Set.of("CompletableFuture","java.util.concurrent.CompletableFuture").contains(scope.toString());
                if (supported) work = call.getArgument(0);
            }
            if (work != null) {
                launch(call,initializer(work),method.equals("start") ? handle : resultKey(call),scope,lane);
                return;
            }
        }
        for (Expression arg : call.getArguments()) visit(arg,lane);
        if (handle != null && call.getArguments().isEmpty() && lane.conditional == 0) {
            switch (method) {
                case "join", "get" -> { if (ends.containsKey(handle)) edge(ends.get(handle),step(lane)); }
                case "lock", "lockInterruptibly" -> lane.locks.add("lock:"+handle);
                case "unlock" -> lane.locks.remove("lock:"+handle);
                case "countDown", "await" -> {
                    if (initializer(scope) instanceof ObjectCreationExpr c && c.getType().getNameAsString().equals("CountDownLatch")
                            && c.getArguments().size()==1 && c.getArgument(0).toString().equals("1"))
                        (method.equals("await") ? waits : releases).computeIfAbsent(handle,k -> new ArrayList<>()).add(step(lane));
                }
            }
        }
        if (handle != null && method.equals("set") && call.getArguments().size()==1
                && LocalTypes.typeOf(scope).filter(ATOMICS::contains).isPresent()) {
            access(scope,handle+".atomic",lane,true,depends(call.getArgument(0),handle+".atomic",lane),false);
        }
        if ((scope == null || scope.isThisExpr()) && call.getArguments().isEmpty()) helper(method,lane);
    }

    private void launchAsync(MethodCallExpr call, MethodDeclaration method, String bean, Lane caller) {
        if (method.getParameters().size()!=call.getArguments().size()) return;
        for (int i=0;i<call.getArguments().size();i++) {
            var value = call.getArgument(i);
            visit(value,caller);
            String object = key(value);
            if (object!=null && !method.getParameter(i).getType().isPrimitiveType()) bindings.put(method.getParameter(i),object);
        }
        Lane worker = new Lane(++tasks);
        worker.previous = step(caller);
        var previousOwner = owner;
        var previousReceiver = receiver;
        owner = (TypeDeclaration<?>) method.getParentNode().orElseThrow();
        receiver = bean;
        visitMethod(method,worker);
        receiver = previousReceiver;
        owner = previousOwner;
        method.getParameters().forEach(bindings::remove);
        ends.put(resultKey(call),worker.previous);
    }

    private void launch(MethodCallExpr call, Expression work, String result, Expression scope, Lane caller) {
        Lane worker = new Lane(++tasks);
        worker.previous = step(caller);
        int start = step(worker);
        if (call.getNameAsString().startsWith("then")) edge(ends.get(key(scope)),start);
        boolean single = initializer(scope) instanceof MethodCallExpr factory
                && factory.getNameAsString().equals("newSingleThreadExecutor");
        if (single) edge(serial.get(key(scope)),start);
        if (work instanceof LambdaExpr lambda) visit(lambda.getBody(),worker);
        if (work instanceof MethodReferenceExpr ref && ref.getScope().isThisExpr()) helper(ref.getIdentifier(),worker);
        if (result != null) ends.put(result,worker.previous);
        if (single) serial.put(key(scope),worker.previous);
    }

    private String resultKey(MethodCallExpr call) {
        if (call.getParentNode().orElse(null) instanceof VariableDeclarator v) return local(v);
        return "stage@" + call.getRange();
    }

    private String local(Node n) {
        return locals.computeIfAbsent(n,k -> "#"+locals.size());
    }

    private Expression initializer(Expression e) {
        if (e == null || reassigned.contains(e.toString())) return e;
        return LocalTypes.findInitializer(e).map(Nodes::unwrap).orElse(e);
    }

    // Два одинаковых локальных имени внутри разных задач не обозначают один объект.
    private String key(Expression e) { return key(e,0); }

    private String key(Expression e, int depth) {
        if (e == null || depth > 4) return null;
        e = Nodes.unwrap(e);
        if (e.isThisExpr()) return receiver;
        if (e.isClassExpr()) return e.toString();
        if (e instanceof NameExpr name) {
            Node declaration = LocalTypes.findDeclaration(e).orElse(null);
            if (declaration == null) return null;
            if (bindings.containsKey(declaration)) return bindings.get(declaration);
            if (declaration.getParentNode().orElse(null) instanceof FieldDeclaration) return receiver+"."+name;
            if (declaration instanceof VariableDeclarator v && v.getType().isPrimitiveType()) return local(v);
            Expression init = initializer(e);
            if (init != e && (init.isNameExpr() || init.isThisExpr() || init.isFieldAccessExpr())) {
                String alias = key(init,depth+1);
                if (alias != null) return alias;
            }
            return local(declaration);
        }
        if (e instanceof FieldAccessExpr field) {
            String base = key(field.getScope(),depth+1);
            return base == null ? null : base+"."+field.getNameAsString();
        }
        if (e instanceof ArrayAccessExpr array && array.getIndex().isIntegerLiteralExpr()) {
            String base = key(array.getName(),depth+1);
            return base == null ? null : base+"["+array.getIndex()+"]";
        }
        if (e instanceof MethodCallExpr c && (async.containsKey(c) || START.contains(c.getNameAsString()))) return resultKey(c);
        return null;
    }

    private String getKey(Expression e) {
        if (e instanceof MethodCallExpr c && c.getNameAsString().equals("get") && c.getScope().isPresent()
                && LocalTypes.typeOf(c.getScope().get()).filter(ATOMICS::contains).isPresent()) {
            String base = key(c.getScope().get());
            return base == null ? null : base+".atomic";
        }
        return key(e);
    }

    private boolean depends(Expression value, String name, Lane lane) {
        return name != null && value.findFirst(Expression.class, e -> name.equals(getKey(e))
                || e.isNameExpr() && name.equals(lane.snapshots.get(e.toString()))).isPresent();
    }

    private boolean volatileField(Expression e) {
        if (e instanceof FieldAccessExpr field && !field.getScope().isThisExpr())
            return LocalTypes.typeOf(field.getScope()).flatMap(classes::find)
                    .flatMap(t -> t.getFieldByName(field.getNameAsString())).filter(FieldDeclaration::isVolatile).isPresent();
        return LocalTypes.findDeclaration(e).flatMap(Node::getParentNode)
                .filter(p -> p instanceof FieldDeclaration f && f.isVolatile()).isPresent();
    }

    private void access(Expression e, String name, Lane lane, boolean write, boolean update, boolean signal) {
        if (name == null || !name.contains(".") && !name.contains("[") || edges.size() >= LIMIT) return;
        boolean visible = name.endsWith(".atomic") || volatileField(e);
        events.add(new Access(step(lane),lane.id,name,e,Set.copyOf(lane.locks),write,update,visible,signal,lane.guard,Map.copyOf(branches)));
    }

    private boolean conflict(Access a, Access b) {
        return a.task != b.task && (a.write || b.write) && a.key.equals(b.key)
                && !edges.get(a.index).get(b.index) && !edges.get(b.index).get(a.index)
                && Collections.disjoint(a.locks,b.locks)
                && a.branches.entrySet().stream().noneMatch(entry -> Boolean.valueOf(!entry.getValue()).equals(b.branches.get(entry.getKey())));
    }

    private void check(List<Issue> out) {
        if (tasks == 0 || edges.size() >= LIMIT) return;
        releases.forEach((key,signals) -> {
            if (signals.size()==1) waits.getOrDefault(key,List.of()).forEach(i -> edge(signals.getFirst(),i));
        });
        for (int k=0;k<edges.size();k++)
            for (BitSet row : edges) if (row.get(k)) row.or(edges.get(k));
        if (java.util.stream.IntStream.range(0,edges.size()).anyMatch(i -> edges.get(i).get(i))) return;
        Set<String> seen = new HashSet<>();
        Set<Long> published = new HashSet<>();
        for (Access read : events) {
            if (read.guard == null || read.write || read.visible) continue;
            for (Access write : events) {
                if (!write.write || !conflict(write,read)) continue;
                Access signal = events.stream().filter(s -> s.task==write.task && s.signal && s.index>write.index
                        && s.key.equals(read.guard)).findFirst().orElse(null);
                if (signal == null || !signal.branches.equals(write.branches)
                        || events.stream().filter(s -> s.write && s.key.equals(signal.key)).count()!=1) continue;
                Access flag = events.stream().filter(f -> f.task==read.task && !f.write && f.index<read.index
                        && f.key.equals(read.guard)).reduce((a,b) -> b).orElse(null);
                if (flag == null) continue;
                published.add(pair(read,write));
                published.add(pair(signal,flag));
                if (!signal.visible && conflict(signal,flag) && seen.add("flag"+signal.key))
                    out.add(new Issue(Kind.PUBLICATION,flag.site,"Чтение " + read.site + " зависит от флага "
                            + flag.site + " без гарантированного порядка между задачами"));
            }
        }
        Set<String> updates = new HashSet<>();
        for (Access a : events) for (Access b : events)
            if (a.update && b.write && conflict(a,b)) updates.add(a.key);
        for (Access a : events) for (Access b : events) {
            if (a.index >= b.index || !conflict(a,b) || published.contains(pair(a,b))) continue;
            boolean split = a.write && b.write && (a.update || b.update);
            if (!split && (a.visible || b.visible || updates.contains(a.key))) continue;
            Kind kind = split ? Kind.ATOMICITY : Kind.RACE;
            if (!seen.add(kind + a.key)) continue;
            String detail = split ? "Чтение и запись не составляют единую атомарную операцию" :
                    "Нет общего монитора или гарантированного порядка";
            out.add(new Issue(kind,b.site,detail+" для "+b.site+" (другое обращение на строке "
                    + a.site.getBegin().map(p -> p.line).orElse(1) + ")"));
        }
    }

    private static long pair(Access a, Access b) {
        return (long) Math.min(a.index,b.index)*LIMIT + Math.max(a.index,b.index);
    }
}
