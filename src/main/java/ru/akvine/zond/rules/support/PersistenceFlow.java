package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.beans.Introspector;
import java.util.*;

/** У каждого persistence context и каждой сущности своя идентичность, не зависящая от имени ссылки. */
public final class PersistenceFlow {
    public enum Kind { ENTITY, SESSION }
    private enum Status { NEW, MANAGED, DETACHED, REMOVED }
    private record Entity(int context, String type, Status status, boolean proxy) {
        Entity update(int owner, Status next) { return new Entity(owner, type, next, proxy); }
    }

    private static final Set<String> CONTEXTS = Set.of("EntityManager", "Session");
    private static final Set<String> OPERATIONS = Set.of("find","load","getReference","get","persist","remove",
            "merge","refresh","lock","detach","evict","clear","close","flush","createQuery","createNativeQuery");
    private static final Set<String> TO_MANY = Set.of("OneToMany","ManyToMany","ElementCollection");
    private static final Set<String> TO_ONE = Set.of("OneToOne","ManyToOne");

    private final Review scan;
    private final Kind kind;
    private int next;
    private final Map<String,Integer> names = new HashMap<>();
    private final Map<Integer,Entity> entities = new HashMap<>();
    private final Set<Integer> contexts = new HashSet<>(), closed = new HashSet<>();
    private final Set<String> loaded = new HashSet<>();

    private PersistenceFlow(Review scan, Kind kind) { this.scan = scan; this.kind = kind; }

    public static void inspect(Review scan, Kind kind) {
        scan.methods().filter(m -> m.getBody().isPresent() && m.findFirst(MethodCallExpr.class,
                c -> OPERATIONS.contains(c.getNameAsString())).isPresent())
                .forEach(m -> new PersistenceFlow(scan,kind).block(m.getBody().orElseThrow()));
    }

    private boolean block(BlockStmt block) {
        for (Statement statement : block.getStatements()) {
            if (statement instanceof ReturnStmt ret) {
                ret.getExpression().ifPresent(this::eval);
                return false;
            }
            if (statement instanceof ThrowStmt) return false;
            if (statement instanceof ExpressionStmt e) eval(e.getExpression());
            else if (statement instanceof BlockStmt inner) {
                if (!block(inner)) return false;
            }
            else if (statement instanceof TryStmt t && t.getCatchClauses().isEmpty()) {
                List<Integer> resources = new ArrayList<>();
                for (var resource : t.getResources()) resources.add(eval(resource));
                boolean normal = block(t.getTryBlock());
                resources.stream().filter(contexts::contains).forEach(this::close);
                if (t.getFinallyBlock().isPresent() && !block(t.getFinallyBlock().get())) return false;
                if (!normal) return false;
            } else if (statement instanceof IfStmt branch) {
                eval(branch.getCondition());
                var yes = fork();
                boolean thenContinues = yes.body(branch.getThenStmt());
                boolean elseContinues = branch.getElseStmt().map(this::body).orElse(true);
                if (!thenContinues && !elseContinues) return false;
                if (!thenContinues) continue;
                if (!elseContinues) {
                    adopt(yes);
                    continue;
                }
                next = Math.max(next,yes.next);
                // Факт сохраняется только на всех продолжающихся путях.
                names.entrySet().removeIf(e -> !e.getValue().equals(yes.names.get(e.getKey())));
                entities.entrySet().removeIf(e -> !e.getValue().equals(yes.entities.get(e.getKey())));
                closed.retainAll(yes.closed);
                loaded.addAll(yes.loaded);
            } else {
                names.clear();
                entities.clear();
                closed.clear();
            }
        }
        return true;
    }

    private boolean body(Statement stmt) {
        if (stmt instanceof BlockStmt block) return block(block);
        if (stmt instanceof ReturnStmt r) {
            r.getExpression().ifPresent(this::eval);
            return false;
        }
        if (stmt instanceof ThrowStmt) return false;
        if (stmt instanceof ExpressionStmt e) eval(e.getExpression());
        else { names.clear(); entities.clear(); }
        return true;
    }

    private void adopt(PersistenceFlow branch) {
        next = branch.next;
        names.clear();
        names.putAll(branch.names);
        entities.clear();
        entities.putAll(branch.entities);
        contexts.clear();
        contexts.addAll(branch.contexts);
        closed.clear();
        closed.addAll(branch.closed);
        loaded.clear();
        loaded.addAll(branch.loaded);
    }

    private PersistenceFlow fork() {
        var copy = new PersistenceFlow(scan,kind);
        copy.adopt(this);
        return copy;
    }

    private static String reference(Expression e) {
        if (e.isNameExpr() && LocalTypes.findDeclaration(e).flatMap(n -> n.getParentNode())
                .filter(FieldDeclaration.class::isInstance).isPresent()) return "this." + e;
        return e.toString();
    }

    private int eval(Expression expression) {
        Expression e = Nodes.unwrap(expression);
        if (e instanceof VariableDeclarationExpr declaration) {
            int id = 0;
            for (var v : declaration.getVariables()) {
                id = v.getInitializer().map(this::eval).orElse(0);
                if (CONTEXTS.contains(LocalTypes.typeName(v.getType()))) {
                    if (id == 0) id = ++next;
                    contexts.add(id);
                }
                names.put(v.getNameAsString(), id);
            }
            return id;
        }
        if (e instanceof AssignExpr assignment && assignment.getTarget().isNameExpr()) {
            int id = eval(assignment.getValue());
            names.put(reference(assignment.getTarget()), id);
            return id;
        }
        if (e instanceof ObjectCreationExpr object) {
            int id = ++next;
            entities.put(id,new Entity(0,object.getType().getNameAsString(),Status.NEW,false));
            return id;
        }
        if (e instanceof NameExpr || e instanceof FieldAccessExpr) {
            String name = reference(e);
            if (names.containsKey(name)) return names.get(name);
            if (LocalTypes.typeOf(e).filter(CONTEXTS::contains).isPresent()) {
                int id = ++next;
                names.put(name,id);
                contexts.add(id);
                return id;
            }
        }
        if (!(e instanceof MethodCallExpr call)) return 0;
        String method = call.getNameAsString();
        int owner = call.getScope().map(this::eval).orElse(0);
        int[] args = call.getArguments().stream().mapToInt(this::eval).toArray();
        if (Set.of("openSession","createEntityManager").contains(method)
                && call.getScope().flatMap(LocalTypes::typeOf).filter(t -> t.equals("SessionFactory")
                || t.equals("EntityManagerFactory")).isPresent()) {
            contexts.add(++next);
            return next;
        }
        if (contexts.contains(owner) && OPERATIONS.contains(method)) return operation(owner,call,args);
        Entity entity = entities.get(owner);
        if (entity != null && method.startsWith("get") && method.length() > 3 && args.length == 0)
            access(owner,entity,call);
        if (method.equals("initialize") && args.length == 1 && entities.containsKey(args[0])
                && call.getScope().filter(s -> s.toString().endsWith("Hibernate")).isPresent()) {
            var value = entities.get(args[0]);
            if (value.status==Status.MANAGED) loaded.add(args[0]+".*");
            if (kind==Kind.SESSION && value.proxy && value.status==Status.DETACHED && !loaded.contains(args[0]+".*"))
                scan.report(call,"Инициализация отсоединённого прокси без открытой сессии");
            return 0;
        }
        if (method.equals("unwrap") && contexts.contains(owner)) return owner;
        for (int id : args) {
            if (contexts.contains(id)) entities.entrySet().removeIf(it -> it.getValue().context == id);
        }
        return 0;
    }

    private int operation(int owner, MethodCallExpr call, int[] args) {
        String method = call.getNameAsString();
        if (closed.contains(owner) && !method.equals("close")) {
            if (kind == Kind.SESSION) scan.report(call, "Вызов " + method + " после close() у той же сессии");
            return 0;
        }
        if (method.equals("clear") || method.equals("close")) {
            if (method.equals("close")) closed.add(owner);
            detachAll(owner);
        }
        if (args.length == 0) return 0;
        if (Set.of("get","find","getReference","load").contains(method) && call.getArgument(0).isClassExpr()) {
            String type = LocalTypes.typeName(call.getArgument(0).asClassExpr().getType());
            entities.put(++next,new Entity(owner,type, Status.MANAGED,method.equals("getReference") || method.equals("load")));
            return next;
        }
        int id = args[0];
        Entity entity = entities.get(id);
        if (method.equals("merge")) {
            if (entity != null && entity.status == Status.MANAGED && entity.context == owner) return id;
            if (entity != null && entity.status == Status.REMOVED && entity.context == owner) invalid(call,entity);
            entities.put(++next,new Entity(owner,entity == null ? "" : entity.type,Status.MANAGED,false));
            return next;
        }
        if (entity == null || entity.context != 0 && entity.context != owner) return 0;
        switch (method) {
            case "persist" -> {
                if (entity.status == Status.DETACHED) invalid(call,entity);
                else entities.put(id, entity.update(owner,Status.MANAGED));
            }
            case "detach", "evict" -> {
                if (entity.status == Status.MANAGED) entities.put(id,entity.update(owner,Status.DETACHED));
            }
            case "remove" -> {
                if (entity.status == Status.DETACHED) invalid(call,entity);
                if (entity.status == Status.MANAGED) entities.put(id,entity.update(owner,Status.REMOVED));
            }
            case "refresh", "lock" -> {
                if (entity.status != Status.MANAGED) invalid(call,entity);
            }
        }
        return 0;
    }

    private void close(int owner) { closed.add(owner); detachAll(owner); }

    private void detachAll(int owner) {
        entities.replaceAll((id,entity) -> entity.context == owner && entity.status == Status.MANAGED
                ? entity.update(owner,Status.DETACHED) : entity);
    }

    private void invalid(MethodCallExpr call, Entity entity) {
        if (kind == Kind.ENTITY) scan.report(call, call.getNameAsString() + " получает " + call.getArgument(0)
                + " в состоянии " + entity.status + ". Проверьте принадлежность текущему контексту");
    }

    private void access(int id, Entity entity, MethodCallExpr call) {
        if (kind != Kind.SESSION || entity.status == Status.NEW) return;
        String name = Introspector.decapitalize(call.getNameAsString().substring(3));
        if (name.equals("id") || name.equals("class")) return;
        FieldDeclaration field = scan.classes().find(entity.type).flatMap(c -> c.getFieldByName(name)).orElse(null);
        boolean lazy = field != null && (Annotations.hasAny(field,TO_MANY) && !field.toString().contains("EAGER")
                || Annotations.hasAny(field,TO_ONE) && field.toString().contains("LAZY"));
        boolean deref = call.getParentNode().filter(n -> n instanceof MethodCallExpr m
                && (m.getScope().orElse(null)==call || m.getNameAsString().equals("initialize"))).isPresent();
        String key = id + "." + name;
        boolean proxy = entity.proxy && !loaded.contains(id+".*");
        if (entity.status == Status.MANAGED) {
            if (proxy) loaded.add(id+".*");
            if (deref) loaded.add(key);
        } else if (entity.status == Status.DETACHED && (proxy || lazy && deref && !loaded.contains(key))) {
            scan.report(call,"Доступ к " + name + " после выхода сущности из контекста без известной инициализации");
        }
    }
}
