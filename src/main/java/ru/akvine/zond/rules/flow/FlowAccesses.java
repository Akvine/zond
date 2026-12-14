package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Имена, от которых зависят факты анализа одного метода.
 * До разрешения имени запись в x может означать изменение локальной переменной или поля this.x.
 */
public final class FlowAccesses {
    private static final String THIS = "this.";

    private final BlockStmt method;
    private final Set<String> fields;
    private Set<String> methodWrites;

    public FlowAccesses(BlockStmt method, Set<String> fields) {
        this.method = method;
        this.fields = fields;
    }

    /**
     * Записи во всём методе нужны одновременно для обычного выхода, обоих результатов
     * логического предиката и исключений. Вложенные блоки не удерживаем в кеше.
     */
    public Set<String> assignedIn(Node node) {
        if (node == method && methodWrites != null) {
            return methodWrites;
        }
        if (node instanceof NameExpr || node instanceof LiteralExpr) {
            return Set.of();
        }

        Set<String> assigned = new HashSet<>();
        boolean callsOwnMethod = false;
        Node.PreOrderIterator nodes = new Node.PreOrderIterator(node);
        while (nodes.hasNext()) {
            Node current = nodes.next();
            if (current instanceof AssignExpr assignment) {
                addTarget(assigned, assignment.getTarget());
            } else if (current instanceof UnaryExpr unary && isUpdate(unary)) {
                addTarget(assigned, unary.getExpression());
            } else if (!callsOwnMethod && current instanceof MethodCallExpr call) {
                callsOwnMethod = call.getScope().map(scope -> scope.isThisExpr() || scope.isSuperExpr()).orElse(true);
            }
        }
        // Даже при нескольких вызовах своего метода все поля достаточно добавить один раз.
        if (callsOwnMethod) {
            assigned.addAll(fields);
        }
        if (node == method) {
            methodWrites = Collections.unmodifiableSet(assigned);
            return methodWrites;
        }
        return assigned;
    }

    public static boolean isUpdate(UnaryExpr expression) {
        return switch (expression.getOperator()) {
            case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
            default -> false;
        };
    }

    public static void addTarget(Set<String> names, Expression target) {
        if (target instanceof NameExpr name) {
            names.add(name.getNameAsString());
            names.add(THIS + name.getNameAsString());
        } else if (target instanceof FieldAccessExpr access && access.getScope().isThisExpr()) {
            names.add(THIS + access.getNameAsString());
        }
    }

    public static Set<String> namesIn(Expression expression) {
        if (expression instanceof NameExpr name) {
            return Set.of(name.getNameAsString(), THIS + name.getNameAsString());
        }
        Set<String> names = new HashSet<>();
        expression.walk(NameExpr.class, name -> addTarget(names, name));
        return names;
    }
}
