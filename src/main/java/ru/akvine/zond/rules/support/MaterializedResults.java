package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.Set;

/** Связь между материализацией результата и единственным потребителем в той же итерации. */
public final class MaterializedResults {
    private static final Set<String> EFFECTS = Set.of("save", "saveAll", "delete", "remove", "put", "add",
            "set", "clear", "incrementAndGet", "getAndIncrement", "append", "write", "send", "publish", "emit",
            "submit", "submitListenable", "invokeAll", "invokeAny", "execute", "supplyAsync", "runAsync", "start",
            "startVirtualThread", "sendAsync", "subscribe", "enqueue", "schedule", "fork", "evict", "detach", "flush");
    private static final Set<String> MUTATING_PREFIXES = Set.of("remove", "delete", "clear", "save", "update",
            "insert", "add", "set", "evict", "detach", "submit", "publish", "dispatch", "enqueue", "append");

    private MaterializedResults() {
    }

    public static boolean listCollector(Expression input) {
        return LocalTypes.initialExpression(input) instanceof MethodCallExpr call
                && (call.getNameAsString().equals("toList") || call.getNameAsString().equals("toUnmodifiableList"))
                && call.getArguments().isEmpty() && LibrarySymbols.on(call, "java.util.stream.Collectors");
    }

    public static Expression use(Expression expression) {
        return use(expression, false);
    }

    public static Expression use(Expression expression, boolean adjacent) {
        Expression current = expression;
        for (int step = 0; step < 16; step++) {
            Node parent = current.getParentNode().orElse(null);
            if (parent instanceof EnclosedExpr enclosed) {
                current = enclosed;
                continue;
            }
            if (!(parent instanceof VariableDeclarator local)) {
                return current;
            }
            if (!(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
                return null;
            }
            NameExpr read = StreamDemand.singleRead(local);
            if (read == null || adjacent && !nextStatement(local, read)
                    || Loops.enclosingIteration(read).orElse(null) != Loops.enclosingIteration(local).orElse(null)
                    || read.findAncestor(LambdaExpr.class).orElse(null) != local.findAncestor(LambdaExpr.class).orElse(null)
                    || Nodes.invocationOwner(read).orElse(null) != Nodes.invocationOwner(local).orElse(null)
                    || referenced(local)) {
                return null;
            }
            current = read;
        }
        return null;
    }

    /** Поток можно продолжить сразу. Через произвольный код снимок данных уже нельзя считать избыточным. */
    public static boolean nextStatement(Node declaration, Node read) {
        Statement left = statement(declaration);
        Statement right = statement(read);
        if (left == null || right == null || !(left.getParentNode().orElse(null) instanceof BlockStmt block)
                || right.getParentNode().orElse(null) != block) {
            return false;
        }
        Statement previous = null;
        for (Statement current : block.getStatements()) {
            if (current == right) {
                return previous == left;
            }
            previous = current;
        }
        return false;
    }

    public static Statement statement(Node site) {
        for (Node node = site; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof Statement statement) {
                return statement;
            }
        }
        return null;
    }

    /** JavaParser может представить receiver::method как TypeExpr, без NameExpr для локальной переменной. */
    public static boolean referenced(VariableDeclarator local) {
        Node scope = Nodes.localBindingScope(local).orElse(null);
        return scope == null || scope.findFirst(MethodReferenceExpr.class, reference ->
                MethodReferences.receiverName(reference).equals(local.getNameAsString())
                        && LocalTypes.findDeclaration(reference, local.getNameAsString()).orElse(null) == local).isPresent();
    }

    public static MethodCallExpr receiverCall(Expression expression) {
        if (expression != null && expression.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == expression) {
            return call;
        }
        return null;
    }

    /** После замены на count, anyMatch или findFirst часть пользовательского кода может не выполниться. */
    public static boolean visibleEffects(Expression stream) {
        Expression current = stream;
        for (int depth = 0; depth < 24; depth++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr call)
                    || !TraversalSource.stage(call.getNameAsString())) {
                return false;
            }
            if (call.getNameAsString().equals("peek") || call.getArguments().stream().anyMatch(MaterializedResults::writes)) {
                return true;
            }
            if (call.getScope().isEmpty()) {
                return false;
            }
            current = call.getScope().orElseThrow();
        }
        return true;
    }

    public static boolean writes(Expression action) {
        return action.findFirst(AssignExpr.class).isPresent()
                || action.findFirst(UnaryExpr.class, unary -> unary.getOperator().isPostfix()
                || unary.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT
                || unary.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT).isPresent()
                || action.findFirst(MethodCallExpr.class, call -> effect(call.getNameAsString())).isPresent()
                || action.findFirst(MethodReferenceExpr.class, ref -> effect(ref.getIdentifier())).isPresent();
    }
    public static boolean effect(String name) {
        if (EFFECTS.contains(name)) {
            return true;
        }
        for (String prefix : MUTATING_PREFIXES) {
            if (name.length() > prefix.length() && name.startsWith(prefix)
                    && Character.isUpperCase(name.charAt(prefix.length()))) {
                return true;
            }
        }
        return false;
    }

    /** Вызов у владельца исходной коллекции может менять её состав в середине прохода. */
    public static boolean touchesOwner(Expression stream, Expression action) {
        Expression current = stream;
        for (int step = 0; step < 24; step++) {
            Expression value = LocalTypes.aliasReference(current);
            Node owner = LocalTypes.findDeclaration(value).orElse(null);
            if (owner != null && references(action, owner)) {
                return true;
            }
            if (!(LocalTypes.initialExpression(value) instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
                break;
            }
            current = call.getScope().orElseThrow();
        }
        return false;
    }

    public static boolean references(Expression action, Node owner) {
        return action.findFirst(NameExpr.class, name -> LocalTypes.aliasRoot(name).orElse(null) == owner).isPresent()
                || action.findFirst(MethodReferenceExpr.class, reference -> {
                    String receiver = MethodReferences.receiverName(reference);
                    return !receiver.isEmpty() && LocalTypes.findDeclaration(reference, receiver).orElse(null) == owner;
                }).isPresent();
    }
}
