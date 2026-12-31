package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Связь между исходным списком и производным. У простого префикса размеры различаются, но индексы совпадают. */
public record ListSubset(Node original, Node change, boolean shifts) {
    private static final Set<String> PASS_THROUGH = Set.of("map", "peek", "sequential", "parallel", "unordered", "boxed");
    private static final Set<String> REMOVALS = Set.of("removeIf", "removeAll", "retainAll", "remove");

    public static ListSubset of(Node candidate, Node read) {
        if (!(candidate instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || !variable.getType().isVarType() && !LinearSources.listType(variable.getType())) {
            return null;
        }
        Expression assignment = valueBefore(variable, read);
        if (assignment == null) {
            return null;
        }
        Expression value = Nodes.unwrap(assignment);
        for (int step = 0; step < 8; step++) {
            if (value instanceof ObjectCreationExpr copy && LinearSources.listType(copy.getType())
                    && copy.getArguments().size() == 1) {
                value = Nodes.unwrap(copy.getArgument(0));
            } else if (value instanceof MethodCallExpr call && call.getArguments().size() == 1
                    && (call.getNameAsString().equals("copyOf") && LibrarySymbols.on(call, "java.util.List")
                    || call.getNameAsString().equals("unmodifiableList") && LibrarySymbols.on(call, "java.util.Collections"))) {
                value = Nodes.unwrap(call.getArgument(0));
            } else {
                break;
            }
        }
        if (value instanceof MethodCallExpr call && call.getScope().isPresent()) {
            if (call.getNameAsString().equals("subList") && call.getArguments().size() == 2) {
                return slice(call);
            }
            if (listTerminal(call)) {
                return pipeline(call);
            }
        }
        Node original = LocalTypes.aliasRoot(value).orElse(null);
        Node scope = Nodes.localBindingScope(variable).orElse(null);
        if (original == null || scope == null || value == assignment) {
            return null;
        }
        return scope.findFirst(MethodCallExpr.class, call -> REMOVALS.contains(call.getNameAsString())
                && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == variable
                && Evidence.between(assignment, call, read) && !ConstantValues.isUnreachable(call, null))
                .map(call -> new ListSubset(original, call, true)).orElse(null);
    }

    public static Expression valueBefore(VariableDeclarator variable, Node read) {
        Expression value = variable.getInitializer().orElse(null);
        if (!ConstantValues.isReassigned(variable)) {
            return value;
        }
        Node scope = Nodes.localBindingScope(variable).orElse(null);
        if (scope == null) {
            return null;
        }
        for (AssignExpr write : scope.findAll(AssignExpr.class)) {
            if (!Evidence.before(write, read) || LocalTypes.findDeclaration(write.getTarget()).orElse(null) != variable) {
                continue;
            }
            if (write.getOperator() != AssignExpr.Operator.ASSIGN
                    || !(write.getParentNode().orElse(null) instanceof ExpressionStmt statement)) {
                return null;
            }
            if (statement.getParentNode().orElse(null) instanceof BlockStmt block && Nodes.isInside(read, block)) {
                value = write.getValue();
            } else if (!emptyFallback(variable, statement)) {
                return null;
            }
        }
        return value;
    }

    /** Если результат пуст, допускается переход к резервному списку. Путь с непустой выборкой остаётся. */
    public static boolean emptyFallback(VariableDeclarator variable, ExpressionStmt statement) {
        Node branch = statement.getParentNode().orElse(null);
        if (branch instanceof BlockStmt block) {
            branch = block.getParentNode().orElse(null);
        }
        return branch instanceof IfStmt conditional && Nodes.isInside(statement, conditional.getThenStmt())
                && Nodes.unwrap(conditional.getCondition()) instanceof MethodCallExpr empty
                && empty.getNameAsString().equals("isEmpty") && empty.getArguments().isEmpty()
                && empty.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == variable;
    }

    public static ListSubset slice(MethodCallExpr call) {
        Expression receiver = call.getScope().orElseThrow();
        Node original = LocalTypes.aliasRoot(receiver).orElse(null);
        long start = IterationBounds.nonNegative(call.getArgument(0));
        if (original == null || !LinearSources.isList(receiver) || start < 0) {
            return null;
        }
        SelectionIndex end = SelectionIndex.sizeOf(call.getArgument(1));
        if (start == 0 && end != null && end.source() == original) {
            return null;
        }
        return new ListSubset(original, call, start > 0);
    }

    public static boolean listTerminal(MethodCallExpr call) {
        if (call.getNameAsString().equals("toList")) {
            return call.getArguments().isEmpty();
        }
        return call.getNameAsString().equals("collect") && call.getArguments().size() == 1
                && Nodes.unwrap(call.getArgument(0)) instanceof MethodCallExpr collector
                && (collector.getNameAsString().equals("toList") || collector.getNameAsString().equals("toUnmodifiableList"))
                && LibrarySymbols.on(collector, "java.util.stream.Collectors");
    }

    public static ListSubset pipeline(MethodCallExpr terminal) {
        Expression current = terminal.getScope().orElseThrow();
        Node change = null;
        boolean shifts = false;
        for (int step = 0; step < 24; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr stage) || stage.getScope().isEmpty()) {
                return null;
            }
            current = stage.getScope().orElseThrow();
            String name = stage.getNameAsString();
            if ((name.equals("stream") || name.equals("parallelStream")) && stage.getArguments().isEmpty()) {
                Node root = LocalTypes.aliasRoot(current).orElse(null);
                return root == null || change == null ? null : new ListSubset(root, change, shifts);
            }
            if (name.equals("distinct") || name.equals("dropWhile") || name.equals("filter") && !alwaysTrue(stage)
                    || name.equals("skip") && stage.getArguments().size() == 1 && IterationBounds.nonNegative(stage.getArgument(0)) > 0) {
                change = stage;
                shifts = true;
            } else if (name.equals("limit") || name.equals("takeWhile")) {
                change = stage;
            } else if (!PASS_THROUGH.contains(name) && !name.equals("filter") && !name.equals("skip")) {
                return null;
            }
        }
        return null;
    }

    public static boolean alwaysTrue(MethodCallExpr call) {
        return call.getArguments().size() == 1 && call.getArgument(0) instanceof LambdaExpr predicate
                && predicate.getExpressionBody().filter(Expression::isBooleanLiteralExpr)
                .filter(value -> value.asBooleanLiteralExpr().getValue()).isPresent();
    }
}
