package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.WhileStmt;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** Запись в поле не означает, что флаг хранится как данные. Решение о выполнении может принимать потребитель. */
public final class BooleanControls {
    private static final int MAX_USES = 256;
    private static final Set<BinaryExpr.Operator> LOGIC = Set.of(BinaryExpr.Operator.AND, BinaryExpr.Operator.OR,
            BinaryExpr.Operator.BINARY_AND, BinaryExpr.Operator.BINARY_OR, BinaryExpr.Operator.XOR,
            BinaryExpr.Operator.EQUALS, BinaryExpr.Operator.NOT_EQUALS);
    private final Map<VariableDeclarator, Boolean> controls = new IdentityHashMap<>();
    private final CallGraph graph;

    public BooleanControls(CallGraph graph) {
        this.graph = graph;
    }

    public boolean controlsBehavior(Expression target) {
        if (!(LocalTypes.findDeclaration(target).orElse(null) instanceof VariableDeclarator member)) {
            return false;
        }
        return controls.computeIfAbsent(member, this::trace);
    }

    public boolean trace(VariableDeclarator member) {
        Node owner = member.findAncestor(TypeDeclaration.class).orElse(null);
        if (owner == null) {
            return false;
        }
        ArrayDeque<Expression> pending = new ArrayDeque<>();
        Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        reads(member, owner, pending);
        while (!pending.isEmpty()) {
            Expression value = pending.removeFirst();
            if (!seen.add(value)) {
                continue;
            }
            if (seen.size() > MAX_USES) {
                return true;
            }
            Node parent = value.getParentNode().orElse(null);
            if (condition(parent, value)) {
                return true;
            }
            if (parent instanceof Expression operation && preserves(operation, value)) {
                pending.add(operation);
            } else if (parent instanceof VariableDeclarator alias && !ConstantValues.isReassigned(alias)) {
                Nodes.localBindingScope(alias).ifPresent(scope -> reads(alias, scope, pending));
            } else if (parent instanceof ForEachStmt loop && loop.getIterable() == value) {
                reads(loop.getVariable().getVariable(0), loop.getBody(), pending);
            } else if (parent instanceof ReturnStmt result
                    && Nodes.enclosingCallable(result).orElse(null) instanceof MethodDeclaration getter
                    && getter.getParameters().isEmpty() && !Nodes.isInNestedScope(result, getter)) {
                for (CallGraph.Call call : graph.callsTo(getter)) {
                    pending.add(call.site());
                }
            }
        }
        return false;
    }

    public static boolean condition(Node parent, Expression value) {
        return parent instanceof IfStmt branch && branch.getCondition() == value
                || parent instanceof ConditionalExpr choice && choice.getCondition() == value
                || parent instanceof WhileStmt loop && loop.getCondition() == value
                || parent instanceof DoStmt repeat && repeat.getCondition() == value
                || parent instanceof ForStmt counter && counter.getCompare().orElse(null) == value;
    }

    public static boolean preserves(Expression operation, Expression value) {
        if (operation instanceof MethodCallExpr call) {
            return call.getNameAsString().equals("booleanValue") && call.getArguments().isEmpty()
                    || call.getNameAsString().equals("equals") && call.getArguments().size() == 1
                    && !call.getArgument(0).isNullLiteralExpr();
        }
        return operation instanceof EnclosedExpr || operation instanceof CastExpr
                || operation instanceof ArrayAccessExpr access && access.getName() == value
                || operation instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT
                || operation instanceof BinaryExpr binary && LOGIC.contains(binary.getOperator())
                && !binary.getLeft().isNullLiteralExpr() && !binary.getRight().isNullLiteralExpr();
    }

    public static void reads(VariableDeclarator variable, Node scope, ArrayDeque<Expression> pending) {
        String name = variable.getNameAsString();
        scope.walk(Expression.class, use -> {
            boolean matches = use.isNameExpr() && use.asNameExpr().getNameAsString().equals(name)
                    || use.isFieldAccessExpr() && use.asFieldAccessExpr().getNameAsString().equals(name);
            if (matches && LocalTypes.findDeclaration(use).orElse(null) == variable) {
                pending.add(use);
            }
        });
    }
}
