package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SynchronizedStmt;

import java.util.HashSet;
import java.util.Set;

/** Блокировки, общие для разных обращений к одному объекту. Монитор mutex и mutex.lock() различаются. */
public final class SharedLocks {
    private static final int MAX_ALIASES = 10;
    private static final Set<String> ENTER = Set.of("lock", "lockInterruptibly");
    private static final Set<String> STAMPED_ENTER = Set.of(
            "writeLock", "readLock", "writeLockInterruptibly", "readLockInterruptibly");
    private static final Set<String> LEAVE = Set.of("unlock", "unlockWrite", "unlockRead");
    private final Node boundary;
    private final boolean staticOnly;
    private final boolean callback;
    private final String owner;

    public SharedLocks(Node boundary, boolean staticOnly, boolean callback) {
        this.boundary = boundary;
        this.staticOnly = staticOnly;
        this.callback = callback;
        this.owner = boundary.findAncestor(ClassOrInterfaceDeclaration.class)
                .map(ClassOrInterfaceDeclaration::getNameAsString).orElse("");
    }

    public static boolean serializes(Node access, Expression action) {
        Set<String> held = new SharedLocks(action, false, true).at(access);
        return TaskLocks.excludeEachOther(held, held);
    }

    public Set<String> at(Node site) {
        return at(site, null);
    }

    /** Проверяет непрерывное владение. Повторный захват того же объекта не закрывает промежуток. */
    public Set<String> continuous(Node first, Node last, Set<String> inherited) {
        Set<String> held = new HashSet<>(at(first, last));
        held.retainAll(at(last));
        held.addAll(inherited);
        if (held.isEmpty()) {
            return Set.of();
        }
        return new LockInterval(this, inherited).continuous(boundary, first, last, held);
    }

    public Set<String> at(Node site, Node through) {
        Set<String> held = new HashSet<>();
        Set<String> released = new HashSet<>();
        for (Node node = site; node != null && node != boundary; node = node.getParentNode().orElse(null)) {
            Node parent = node.getParentNode().orElse(null);
            if (through != null && !Nodes.isInside(through, node) && !(parent instanceof BlockStmt)) {
                continue;
            }
            if (parent instanceof SynchronizedStmt guard && guard.getBody() == node) {
                String key = identity(guard.getExpression(), 0, false);
                if (key != null) {
                    held.add("monitor:" + key);
                }
            } else if (parent instanceof BlockStmt block && node instanceof Statement current
                    && (through == null || Nodes.isInside(through, block))) {
                precedingLocks(block, current, held, released);
            } else if (parent instanceof IfStmt branch && branch.getThenStmt() == node) {
                Expression condition = Nodes.unwrap(branch.getCondition());
                if (condition instanceof MethodCallExpr call && call.getNameAsString().equals("tryLock")) {
                    acquire(call, held, released);
                }
            }
        }
        if (boundary instanceof MethodDeclaration method && method.isSynchronized()) {
            if (method.isStatic()) {
                held.add("monitor:" + owner + ".class");
            } else if (!staticOnly) {
                held.add("monitor:this");
            }
        }
        return Set.copyOf(held);
    }

    public void precedingLocks(BlockStmt block, Statement current, Set<String> held, Set<String> released) {
        int position = 0;
        while (position < block.getStatements().size() && block.getStatement(position) != current) {
            position++;
        }
        for (int i = position - 1; i >= 0; i--) {
            Statement statement = block.getStatement(i);
            if (statement.isExpressionStmt()) {
                Expression operation = statement.asExpressionStmt().getExpression();
                if (operation instanceof VariableDeclarationExpr locals) {
                    for (VariableDeclarator local : locals.getVariables()) {
                        local.getInitializer().ifPresent(value -> inspect(value, held, released));
                    }
                } else if (operation instanceof AssignExpr assignment) {
                    inspect(assignment.getValue(), held, released);
                } else {
                    inspect(operation, held, released);
                }
            } else if (statement.isTryStmt() || statement.isIfStmt() || statement.isBlockStmt()) {
                for (MethodCallExpr call : statement.findAll(MethodCallExpr.class)) {
                    if (LEAVE.contains(call.getNameAsString())) {
                        release(call, released);
                    }
                }
            }
        }
    }

    public void inspect(Expression operation, Set<String> held, Set<String> released) {
        if (!(Nodes.unwrap(operation) instanceof MethodCallExpr call)) {
            return;
        }
        String name = call.getNameAsString();
        if (ENTER.contains(name)) {
            acquire(call, held, released);
        } else if (LEAVE.contains(name)) {
            release(call, released);
        } else if (STAMPED_ENTER.contains(name) && call.getScope().filter(SharedLocks::stamped).isPresent()) {
            String key = TaskLocks.view(identity(call.getScope().orElseThrow(), 0, true), name.startsWith("write"));
            if (key != null && !released.contains(key)) {
                held.add(key);
            }
        }
    }

    public static boolean stamped(Expression scope) {
        return LocalTypes.typeOf(scope).filter("StampedLock"::equals).isPresent();
    }

    public void acquire(MethodCallExpr call, Set<String> held, Set<String> released) {
        String key = call.getScope().map(scope -> identity(scope, 0, true)).map(TaskLocks::explicit).orElse(null);
        if (key != null && !released.contains(key)) {
            held.add(key);
        }
    }

    public void release(MethodCallExpr call, Set<String> released) {
        String key = call.getScope().map(scope -> identity(scope, 0, true)).orElse(null);
        if (key == null) {
            return;
        }
        if (call.getScope().filter(SharedLocks::stamped).isPresent()) {
            released.add(TaskLocks.view(key, true));
            released.add(TaskLocks.view(key, false));
        } else {
            released.add(TaskLocks.explicit(key));
        }
    }

    public String identity(Expression expression, int depth, boolean explicit) {
        if (depth > MAX_ALIASES) {
            return null;
        }
        Expression value = Nodes.unwrap(expression);
        if (value.isThisExpr() && value.asThisExpr().getTypeName().isEmpty()) {
            return staticOnly ? null : "this";
        }
        if (value.isClassExpr()) {
            return LocalTypes.typeName(value.asClassExpr().getType()) + ".class";
        }
        if (value instanceof MethodCallExpr call) {
            if (explicit && call.getArguments().isEmpty() && call.getScope().isPresent()
                    && (call.getNameAsString().equals("readLock") || call.getNameAsString().equals("writeLock"))) {
                String lock = identity(call.getScope().get(), depth + 1, true);
                return TaskLocks.view(lock, call.getNameAsString().equals("writeLock"));
            }
            return null;
        }
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        if (declared instanceof VariableDeclarator variable) {
            FieldDeclaration field = variable.getParentNode().filter(FieldDeclaration.class::isInstance)
                    .map(FieldDeclaration.class::cast).orElse(null);
            if (field == null && ConstantValues.isReassigned(variable)) {
                return null;
            }
            Expression initial = variable.getInitializer().map(Nodes::unwrap).orElse(null);
            if (initial != null && (initial.isNameExpr() || initial.isFieldAccessExpr()
                    || initial.isThisExpr() || initial.isClassExpr() || explicit && initial.isMethodCallExpr())) {
                String alias = identity(initial, depth + 1, explicit);
                if (alias != null) {
                    return alias;
                }
            }
            if (field != null && (!staticOnly || field.isStatic()) && stable(variable, field)) {
                return "field:" + variable.getNameAsString();
            }
        }
        if (callback && !staticOnly && declared != null && !Nodes.isInside(declared, boundary)
                && !ConstantValues.isReassigned(declared)) {
            return "captured:" + declared.getBegin().map(Object::toString).orElse("");
        }
        return null;
    }

    public static boolean stable(VariableDeclarator variable, FieldDeclaration field) {
        if (field.isFinal()) {
            return true;
        }
        if (!field.isPrivate() || variable.getInitializer().isEmpty()
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)) {
            return false;
        }
        return type.getMethods().stream().flatMap(method ->
                        method.findAll(AssignExpr.class).stream())
                .noneMatch(write -> LocalTypes.findDeclaration(write.getTarget()).orElse(null) == variable);
    }
}
