package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NonEmptyLists;

import java.util.List;
import java.util.Set;

/** Все операции записи в локальную карту должны гарантировать хотя бы один элемент в каждом значении. */
public record FilledMap(MethodDeclaration factory, VariableDeclarator map) {
    private static final Set<String> MAPS = Set.of("HashMap", "TreeMap", "LinkedHashMap");
    private static final Set<String> LISTS = Set.of("ArrayList", "LinkedList");

    public static boolean returnedBy(MethodCallExpr invocation) {
        MethodDeclaration method = CallFrame.target(invocation);
        if (method == null) {
            return false;
        }
        List<ReturnStmt> returns = method.findAll(ReturnStmt.class, statement -> !Nodes.isInNestedScope(statement, method));
        if (returns.size() != 1 || returns.getFirst().getExpression().isEmpty()) {
            return false;
        }
        Expression value = Nodes.unwrap(returns.getFirst().getExpression().get());
        if (value instanceof MethodCallExpr call) {
            return NonEmptyGroups.grouping(call);
        }
        VariableDeclarator local = LocalTypes.stableLocal(value).orElse(null);
        if (local == null || local.getInitializer().filter(initial -> fresh(initial, MAPS)).isEmpty()) {
            return false;
        }
        return new FilledMap(method, local).allEntriesFilled(value);
    }

    public static boolean fresh(Expression input, Set<String> types) {
        if (!(Nodes.unwrap(input) instanceof ObjectCreationExpr object)
                || !object.getArguments().isEmpty() || object.getAnonymousClassBody().isPresent()) {
            return false;
        }
        String type = object.getType().getNameAsString();
        return types.contains(type) && LibraryTypes.isType(object.getType(), "java.util." + type);
    }

    public boolean allEntriesFilled(Expression result) {
        boolean stored = false;
        for (NameExpr use : factory.findAll(NameExpr.class, name -> refers(name, map))) {
            if (use == result) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call) || call.getScope().orElse(null) != use
                    || Nodes.isInNestedScope(use, factory)) {
                return false;
            }
            switch (call.getNameAsString()) {
                case "computeIfAbsent" -> {
                    if (!fillsImmediately(call) || canSkipAdd(call)) {
                        return false;
                    }
                    stored = true;
                }
                case "put" -> {
                    if (call.getArguments().size() != 2 || !filledAtPut(call)) {
                        return false;
                    }
                    stored = true;
                }
                case "get" -> {
                    if (!safeRead(call)) {
                        return false;
                    }
                }
                case "size", "isEmpty", "containsKey" -> {
                    // Эти операции не возвращают сам список.
                }
                default -> {
                    return false;
                }
            }
        }
        return stored;
    }

    public static boolean refers(Expression name, VariableDeclarator variable) {
        return name.isNameExpr() && name.asNameExpr().getNameAsString().equals(variable.getNameAsString())
                && LocalTypes.findDeclaration(name).orElse(null) == variable;
    }

    public static boolean fillsImmediately(MethodCallExpr call) {
        return call.getArguments().size() == 2 && call.getArgument(1).isLambdaExpr()
                && call.getArgument(1).asLambdaExpr().getExpressionBody().filter(value -> fresh(value, LISTS)).isPresent()
                && call.getParentNode().orElse(null) instanceof MethodCallExpr add && add.getScope().orElse(null) == call
                && addsOne(add);
    }

    /** Если аргумент add выбросит исключение, обработчик может вернуть уже созданную пустую группу. */
    public boolean canSkipAdd(MethodCallExpr call) {
        for (Node node = call; node != null && node != factory; node = node.getParentNode().orElse(null)) {
            if (node instanceof TryStmt attempt && (!attempt.getCatchClauses().isEmpty() || attempt.getFinallyBlock().isPresent())) {
                return true;
            }
        }
        return false;
    }

    public static boolean addsOne(MethodCallExpr call) {
        return Evidence.named(call, "add", "addFirst", "addLast") && call.getArguments().size() == 1;
    }

    public boolean safeRead(MethodCallExpr read) {
        Node node = read;
        while (node.getParentNode().orElse(null) instanceof Expression parent && (parent.isCastExpr() || parent.isEnclosedExpr())) {
            node = parent;
        }
        if (!(node.getParentNode().orElse(null) instanceof VariableDeclarator group)
                || group.getInitializer().orElse(null) != node) {
            return false;
        }
        return factory.findFirst(NameExpr.class, name -> refers(name, group) && !safeUse(name)).isEmpty();
    }

    public boolean safeUse(NameExpr name) {
        Node parent = name.getParentNode().orElse(null);
        if (parent instanceof BinaryExpr test) {
            return (test.getOperator() == BinaryExpr.Operator.EQUALS || test.getOperator() == BinaryExpr.Operator.NOT_EQUALS)
                    && (test.getLeft().isNullLiteralExpr() || test.getRight().isNullLiteralExpr());
        }
        if (parent instanceof AssignExpr assignment && assignment.getTarget() == name) {
            return assignment.getOperator() == AssignExpr.Operator.ASSIGN && fresh(assignment.getValue(), LISTS);
        }
        if (!(parent instanceof MethodCallExpr call)) {
            return false;
        }
        if (call.getScope().orElse(null) == name) {
            return addsOne(call) || Evidence.named(call, "size", "isEmpty", "get");
        }
        return call.getNameAsString().equals("put") && call.getArguments().size() == 2 && call.getArgument(1) == name
                && call.getScope().filter(scope -> refers(scope, map)).isPresent();
    }

    public boolean filledAtPut(MethodCallExpr put) {
        Expression value = Nodes.unwrap(put.getArgument(1));
        if (ListGetFirstWithoutCheckRule.fixedList(value) || NonEmptyLists.nonEmptyFactory(value)) {
            return true;
        }
        Statement insertion = put.findAncestor(Statement.class).orElse(null);
        if (insertion == null || !insertion.isExpressionStmt()
                || insertion.asExpressionStmt().getExpression() != put || canSkipAdd(put)) {
            return false;
        }
        Expression list = value;
        if (value instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && fresh(assignment.getValue(), LISTS)) {
            list = assignment.getTarget();
        }
        if (!(LocalTypes.findDeclaration(list).orElse(null) instanceof VariableDeclarator group)
                || !(group.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || factory.findFirst(NameExpr.class, name -> refers(name, group) && !safeUse(name)).isPresent()) {
            return false;
        }
        if (list == value && !createdAbove(insertion, group)) {
            return false;
        }
        Statement next = following(insertion);
        return next != null && next.isExpressionStmt()
                && next.asExpressionStmt().getExpression() instanceof MethodCallExpr add && addsOne(add)
                && add.getScope().filter(receiver -> refers(receiver, group)).isPresent();
    }

    public static boolean createdAbove(Statement insertion, VariableDeclarator group) {
        if (!(insertion.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        Statement previous = null;
        for (Statement statement : block.getStatements()) {
            if (statement == insertion) {
                break;
            }
            previous = statement;
        }
        return previous != null && previous.isExpressionStmt()
                && previous.asExpressionStmt().getExpression() instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN && refers(assignment.getTarget(), group)
                && fresh(assignment.getValue(), LISTS);
    }

    public static Statement following(Statement current) {
        for (int step = 0; step < 4 && current.getParentNode().orElse(null) instanceof BlockStmt block; step++) {
            boolean found = false;
            for (Statement statement : block.getStatements()) {
                if (found) {
                    return statement;
                }
                found = statement == current;
            }
            if (!(block.getParentNode().orElse(null) instanceof IfStmt branch)) {
                return null;
            }
            current = branch;
        }
        return null;
    }
}
