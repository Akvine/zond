package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RegexFacts;
import ru.akvine.zond.rules.support.ShiftBounds;
import ru.akvine.zond.rules.support.SizeAssertions;
import ru.akvine.zond.rules.support.text.TextPredicates;
import ru.akvine.zond.rules.support.text.TextSearch;
import ru.akvine.zond.rules.support.text.TextValues;

import java.util.Set;
import java.util.function.Predicate;

/** Число элементов, необходимое для конкретного доступа к строке или массиву. */
public record MinimumLength(Expression value, long needed, boolean array) {
    private static final Set<String> NON_EMPTY = Set.of("hasText", "hasLength", "isNotBlank", "isNotEmpty");
    private static final Set<String> EMPTY = Set.of("isBlank", "isEmpty");
    private static final Set<String> FRAGMENTS = Set.of("startsWith", "endsWith", "contains", "equals");

    public static long required(MethodCallExpr call) {
        return TextWindow.forCall(call).minimum();
    }

    public boolean atMost(Node access, long maximum) {
        return maximum >= Integer.MAX_VALUE || Guards.isProven(access, (condition, truth) ->
                condition instanceof BinaryExpr comparison && atMost(comparison, truth, maximum), check -> false);
    }

    public boolean atMost(BinaryExpr comparison, boolean truth, long maximum) {
        BinaryExpr.Operator operator = truth ? comparison.getOperator() : ShiftBounds.negate(comparison.getOperator());
        Expression other = comparison.getRight();
        if (!length(Nodes.unwrap(comparison.getLeft()))) {
            if (!length(Nodes.unwrap(other))) {
                return false;
            }
            operator = ShiftBounds.reverse(operator);
            other = comparison.getLeft();
        }
        Long bound = ConstantOperations.number(other);
        if (bound == null) {
            return false;
        }
        return switch (operator) {
            case LESS -> bound <= maximum + 1;
            case LESS_EQUALS, EQUALS -> bound <= maximum;
            default -> false;
        };
    }

    public boolean proven(Node access) {
        if (needed <= 0) {
            return false;
        }
        if (Guards.isProven(access, this::sufficient, this::checkedBounds) || earlierAccess(access)) {
            return true;
        }
        Node declared = array ? null : LocalTypes.findDeclaration(value).orElse(null);
        return InclusiveArrayBound.stable(declared)
                && new FullMatchChecks(regex -> RegexFacts.analyze(regex, '\0')
                .filter(facts -> facts.length() >= needed).isPresent()).proven(access, declared);
    }

    private boolean sufficient(Expression check, boolean truth) {
        if (evaluated(check)) {
            return true;
        }
        if (check instanceof BinaryExpr comparison) {
            if (atLeast(comparison, truth, this::length, needed, true)) {
                return true;
            }
            TextSearch found = array ? null : TextSearch.successful(comparison, truth);
            return found != null && found.covers(this::sameValue, needed);
        }
        if (!(check instanceof MethodCallExpr call)) {
            return false;
        }
        if (TextPredicates.enough(call, truth, this::sameValue, needed, array)) {
            return true;
        }
        if (array) {
            return false;
        }
        boolean receiver = call.getScope().filter(this::sameValue).isPresent();
        String operation = call.getNameAsString();
        if (truth && receiver && FRAGMENTS.contains(operation) && call.getArguments().size() == 1) {
            return ConstantValues.evaluate(call.getArgument(0))
                    .filter(text -> text instanceof String literal && (literal.length() >= needed
                            || operation.equals("startsWith") && value instanceof NameExpr name
                            && TextPredicates.withSuffix(name, literal, needed))).isPresent();
        }
        if (needed != 1 || !(truth ? NON_EMPTY : EMPTY).contains(operation)) {
            return false;
        }
        return receiver && call.getArguments().isEmpty()
                || call.getArguments().size() == 1 && sameValue(call.getArgument(0));
    }

    public static boolean atLeast(BinaryExpr comparison, boolean truth, Predicate<Expression> subject, long required,
                                  boolean nonNegative) {
        BinaryExpr.Operator op = truth ? comparison.getOperator() : ShiftBounds.negate(comparison.getOperator());
        Expression other = comparison.getRight();
        if (!subject.test(Nodes.unwrap(comparison.getLeft()))) {
            if (!subject.test(Nodes.unwrap(other))) {
                return false;
            }
            op = ShiftBounds.reverse(op);
            other = comparison.getLeft();
        }
        Long bound = ConstantOperations.number(other);
        if (bound == null) {
            return false;
        }
        return switch (op) {
            case GREATER -> bound >= required - 1;
            case GREATER_EQUALS, EQUALS -> bound >= required;
            case NOT_EQUALS -> nonNegative && required == 1 && bound == 0;
            default -> false;
        };
    }

    public boolean checkedBounds(MethodCallExpr check) {
        if (array && SizeAssertions.atLeast(check, needed, this::sameValue, this::length)) {
            return true;
        }
        String method = check.getNameAsString();
        int count = check.getArguments().size();
        if (!(count == 2 && method.equals("checkIndex") || count == 3 && method.equals("checkFromToIndex"))
                || !LibrarySymbols.on(check, "java.util.Objects") || !length(check.getArgument(count - 1))) {
            return false;
        }
        Long position = ConstantOperations.number(check.getArgument(count - 2));
        return position != null && position >= needed - (count == 2 ? 1 : 0);
    }

    public boolean length(Expression expression) {
        if (array) {
            Expression measured = measuredArray(expression);
            return measured != null && sameValue(measured);
        }
        Expression size = LocalTypes.initialExpression(expression);
        return size instanceof MethodCallExpr call && call.getNameAsString().equals("length")
                && call.getArguments().isEmpty() && call.getScope().filter(this::sameValue).isPresent();
    }

    public static Expression measuredArray(Expression expression) {
        Expression size = LocalTypes.initialExpression(expression);
        if (size instanceof FieldAccessExpr field && field.getNameAsString().equals("length")) {
            return field.getScope();
        }
        if (!(size instanceof MethodCallExpr call)) {
            return null;
        }
        if (call.getNameAsString().equals("getLength") && call.getArguments().size() == 1
                && LibrarySymbols.qualified(call, "java.lang.reflect.Array")) {
            return call.getArgument(0);
        }
        // Примитивный массив в asList превращается в один элемент.
        if (call.getNameAsString().equals("size") && call.getArguments().isEmpty()
                && call.getScope().orElse(null) instanceof MethodCallExpr view && view.getNameAsString().equals("asList")
                && view.getTypeArguments().isEmpty() && view.getArguments().size() == 1
                && LibrarySymbols.on(view, "java.util.Arrays")) {
            Expression candidate = view.getArgument(0);
            if (LocalTypes.findDeclaration(candidate).orElse(null) instanceof VariableDeclarator local
                    && local.getType().isArrayType() && !local.getType().asArrayType().getComponentType().isPrimitiveType()) {
                return candidate;
            }
        }
        return null;
    }

    public boolean sameValue(Expression expression) {
        return array ? TextValues.same(expression, value) : TextTransform.same(expression, value);
    }

    private boolean earlierAccess(Node access) {
        for (Node node = access; node != null; node = node.getParentNode().orElse(null)) {
            Node parent = node.getParentNode().orElse(null);
            if (parent instanceof IfStmt branch && node != branch.getCondition() && evaluated(branch.getCondition())) {
                return true;
            }
            if (parent instanceof BinaryExpr binary && node == binary.getRight() && evaluated(binary.getLeft())) {
                return true;
            }
            if (parent instanceof BlockStmt block) {
                for (Statement earlier : block.getStatements()) {
                    if (earlier == node) {
                        break;
                    }
                    if (earlier.isExpressionStmt() && evaluated(earlier.asExpressionStmt().getExpression())) {
                        return true;
                    }
                }
            }
            if (node instanceof LambdaExpr || node instanceof CallableDeclaration<?>) {
                break;
            }
        }
        return false;
    }

    private boolean evaluated(Expression root) {
        if (array) {
            return root.findFirst(ArrayAccessExpr.class, previous -> sameValue(previous.getName())
                    && reachesIndex(previous.getIndex()) && alwaysEvaluated(previous, root)).isPresent();
        }
        return root.findFirst(MethodCallExpr.class, previous ->
                TextWindow.POSITIONS.contains(previous.getNameAsString())
                        && previous.getScope().filter(this::sameValue).isPresent() && required(previous) >= needed
                        && alwaysEvaluated(previous, root)).isPresent();
    }

    private boolean reachesIndex(Expression index) {
        Long previous = ConstantOperations.number(index);
        return previous != null && previous >= needed - 1;
    }

    private static boolean alwaysEvaluated(Node child, Expression root) {
        for (Node node = child; node != root; node = node.getParentNode().orElseThrow()) {
            Node parent = node.getParentNode().orElse(null);
            if (parent == null || parent instanceof LambdaExpr || parent instanceof ObjectCreationExpr
                    || parent instanceof ConditionalExpr choice && choice.getCondition() != node
                    || parent instanceof BinaryExpr binary && binary.getRight() == node
                    && (binary.getOperator() == BinaryExpr.Operator.AND || binary.getOperator() == BinaryExpr.Operator.OR)) {
                return false;
            }
        }
        return true;
    }
}
