package ru.akvine.zond.rules.support.identifiers;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Связывает проверку версии с тем же идентификатором в ветке, тернарном операторе и после раннего выхода. */
public final class UuidBranches {
    public static final Set<String> TIME_FIELDS = Set.of("timestamp", "clockSequence", "node");

    private UuidBranches() {
    }

    public record Comparison(MethodCallExpr property, Expression receiver, long value, boolean equal) {
        public boolean version() {
            return property.getNameAsString().equals("version");
        }
    }

    public static Comparison comparison(MethodCallExpr call) {
        Node node = call;
        while (node.getParentNode().orElse(null) instanceof EnclosedExpr parent) {
            node = parent;
        }
        if (node.getParentNode().orElse(null) instanceof BinaryExpr relation) {
            return parse(relation, call);
        }
        return null;
    }

    private static Comparison parse(BinaryExpr relation, MethodCallExpr call) {
        if (relation.getOperator() != BinaryExpr.Operator.EQUALS && relation.getOperator() != BinaryExpr.Operator.NOT_EQUALS
                || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return null;
        }
        Expression other = Nodes.unwrap(relation.getLeft()) == call ? relation.getRight() : relation.getLeft();
        Long compared = UuidSources.integer(other);
        return compared == null ? null : new Comparison(call, call.getScope().get(), compared,
                relation.getOperator() == BinaryExpr.Operator.EQUALS);
    }

    public static boolean proven(MethodCallExpr use, Expression identifier, boolean versionOne) {
        Node origin = stableRoot(identifier);
        if (origin == null) {
            return false;
        }
        return Guards.guardedByBranch(use, (condition, outcome) -> {
            if (!(condition instanceof BinaryExpr relation)) {
                return false;
            }
            MethodCallExpr property = versionOf(relation.getLeft(), origin);
            if (property == null) {
                property = versionOf(relation.getRight(), origin);
            }
            if (property == null) {
                return false;
            }
            Comparison check = parse(relation, property);
            if (check == null) {
                return false;
            }
            if (outcome == check.equal()) {
                return check.value() >= 0 && check.value() <= 15 && (check.value() == 1) == versionOne;
            }
            return !versionOne && check.value() == 1;
        });
    }

    private static MethodCallExpr versionOf(Expression expression, Node target) {
        if (Nodes.unwrap(expression) instanceof MethodCallExpr call && call.getNameAsString().equals("version")
                && call.getScope().isPresent() && stableRoot(call.getScope().get()) == target) {
            return call;
        }
        return null;
    }

    private static Node stableRoot(Expression expression) {
        Node root = LocalTypes.aliasRoot(Nodes.unwrap(expression)).orElse(null);
        if (root instanceof VariableDeclarator variable && ConstantDeclarations.stable(variable)
                || root instanceof Parameter && !ConstantValues.isReassigned(root)) {
            return root;
        }
        return null;
    }

    /** Если именно эта проверка управляет доступом к полю UUIDv1, ошибку обратного условия
     * сообщаем один раз на вызове, который выбросит исключение. */
    public static boolean controlsTimeAccess(Comparison check) {
        if (!check.version() || check.value() != 1) {
            return false;
        }
        Node scope = Nodes.enclosingCallable(check.property()).orElse(null);
        Node origin = stableRoot(check.receiver());
        return scope != null && origin != null && scope.findFirst(MethodCallExpr.class, use ->
                TIME_FIELDS.contains(use.getNameAsString()) && use.getScope().isPresent()
                        && stableRoot(use.getScope().get()) == origin
                        && Guards.guardedByBranch(use, (condition, outcome) ->
                        condition instanceof BinaryExpr && Nodes.isInside(check.property(), condition))).isPresent();
    }

    public static boolean caught(Node use, String expected) {
        Node boundary = Nodes.enclosingCallable(use).orElse(null);
        for (Node node = use; node != null && node != boundary; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr) {
                return false;
            }
            if (node instanceof TryStmt block && Nodes.isInside(use, block.getTryBlock())) {
                for (CatchClause clause : block.getCatchClauses()) {
                    String[] types = clause.getParameter().getType().asString().split("\\|");
                    for (String type : types) {
                        String name = type.substring(type.lastIndexOf('.') + 1).trim();
                        if (name.equals(expected) || name.equals("RuntimeException") || name.equals("Exception")
                                || name.equals("Throwable")) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }
}
