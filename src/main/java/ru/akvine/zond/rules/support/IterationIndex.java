package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.WhileStmt;

import java.util.Set;

/** Ровно одна позиция монотонного счетчика. Не переносим вывод на изменяющуюся границу. */
public record IterationIndex(Node loop, Statement body, VariableDeclarator counter, boolean ascending,
                             Expression bound, long start, boolean partial) {
    private static final Set<String> READ_ONLY = Set.of("get", "getFirst", "getLast", "size", "indexOf",
            "lastIndexOf", "isEmpty", "contains", "containsAll", "equals", "hashCode");

    public static IterationIndex of(Node loop) {
        if (loop instanceof ForStmt counter) {
            return of(counter);
        }
        if (loop instanceof WhileStmt counter) {
            return of(counter);
        }
        if (loop instanceof ForEachStmt each) {
            return IndexSeries.of(each);
        }
        return null;
    }

    /** Если continue может пропустить обновление, значение счётчика способно повториться. */
    public static IterationIndex of(WhileStmt loop) {
        BinaryExpr comparison = comparison(loop.getCondition());
        if (comparison == null
                || !(loop.getBody() instanceof BlockStmt body) || body.getStatements().isEmpty()
                || !body.getStatements().getLast().orElseThrow().isExpressionStmt()
                || !(body.getStatements().getLast().orElseThrow().asExpressionStmt().getExpression() instanceof UnaryExpr update)
                || !(LocalTypes.findDeclaration(comparison.getLeft()).orElse(null) instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr declaration)
                || body.findFirst(ContinueStmt.class).isPresent() || writesCounter(loop.getCondition(), variable, null)) {
            return null;
        }
        long start = -1;
        if (declaration.getParentNode().orElse(null) instanceof Statement init
                && loop.getParentNode().orElse(null) instanceof BlockStmt parent
                && preceding(parent, loop) == init) {
            start = variable.getInitializer().map(IterationIndex::numeric).orElse(-1L);
        }
        return monotonic(loop, body, variable, update, comparison, start);
    }

    public static Statement preceding(BlockStmt block, Statement current) {
        Statement prior = null;
        for (Statement statement : block.getStatements()) {
            if (statement == current) {
                return prior;
            }
            prior = statement;
        }
        return null;
    }

    /** Проверка слева от && обязательна при каждом входе. Правая часть не должна менять тот же счётчик. */
    public static BinaryExpr comparison(Expression condition) {
        Expression current = Nodes.unwrap(condition);
        while (current instanceof BinaryExpr conjunction && conjunction.getOperator() == BinaryExpr.Operator.AND) {
            current = Nodes.unwrap(conjunction.getLeft());
        }
        return current instanceof BinaryExpr binary ? binary : null;
    }

    public static IterationIndex of(ForStmt loop) {
        BinaryExpr comparison = loop.getCompare().map(IterationIndex::comparison).orElse(null);
        if (comparison == null || loop.getInitialization().size() != 1
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr declaration)
                || !(LocalTypes.findDeclaration(comparison.getLeft()).orElse(null) instanceof VariableDeclarator variable)
                || variable.getParentNode().orElse(null) != declaration) {
            return null;
        }
        UnaryExpr update = null;
        for (Expression expression : loop.getUpdate()) {
            if (expression instanceof UnaryExpr change
                    && LocalTypes.findDeclaration(change.getExpression()).orElse(null) == variable) {
                if (update != null) {
                    return null;
                }
                update = change;
            } else if (writesCounter(expression, variable, null)) {
                return null;
            }
        }
        if (update == null || writesCounter(declaration, variable, null)
                || writesCounter(loop.getCompare().orElseThrow(), variable, null)) {
            return null;
        }
        long start = variable.getInitializer().map(IterationIndex::numeric).orElse(-1L);
        return monotonic(loop, loop.getBody(), variable, update, comparison, start);
    }

    public static IterationIndex monotonic(Node loop, Statement body, VariableDeclarator variable,
                                            UnaryExpr update, BinaryExpr comparison, long start) {
        if (!Set.of("int", "long").contains(variable.getTypeAsString())
                || LocalTypes.findDeclaration(update.getExpression()).orElse(null) != variable
                || LocalTypes.findDeclaration(comparison.getLeft()).orElse(null) != variable) {
            return null;
        }
        boolean up = update.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT
                || update.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT;
        boolean down = update.getOperator() == UnaryExpr.Operator.POSTFIX_DECREMENT
                || update.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT;
        Expression limit = Nodes.unwrap(comparison.getRight());
        boolean descending = down && (comparison.getOperator() == BinaryExpr.Operator.GREATER
                || comparison.getOperator() == BinaryExpr.Operator.GREATER_EQUALS && numeric(limit) >= 0);
        if (!(up && comparison.getOperator() == BinaryExpr.Operator.LESS || descending)
                || !fits(variable, limit) || writesCounter(body, variable, update)) {
            return null;
        }
        return new IterationIndex(loop, body, variable, up, limit, start, false);
    }

    public static boolean fits(VariableDeclarator counter, Expression limit) {
        if (counter.getTypeAsString().equals("long") || LocalTypes.typeOf(limit)
                .filter(Set.of("int", "short", "byte", "Integer", "Short", "Byte")::contains).isPresent()) {
            return true;
        }
        return limit.isFieldAccessExpr() && limit.asFieldAccessExpr().getNameAsString().equals("length")
                || limit instanceof MethodCallExpr call && call.getNameAsString().equals("size")
                && call.getScope().filter(LinearSources::isCollection).isPresent()
                || numeric(limit) >= 0 && numeric(limit) <= Integer.MAX_VALUE;
    }

    public static boolean writesCounter(Node scope, VariableDeclarator counter, UnaryExpr tail) {
        return scope.findFirst(AssignExpr.class,
                assignment -> LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == counter).isPresent()
                || scope.findFirst(UnaryExpr.class, update -> update != tail && changes(update.getOperator())
                        && LocalTypes.findDeclaration(update.getExpression()).orElse(null) == counter).isPresent();
    }

    public static boolean changes(UnaryExpr.Operator operator) {
        return switch (operator) {
            case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
            default -> false;
        };
    }

    public boolean unique(BinaryExpr guard, boolean expected) {
        return atMost(guard, expected, 1);
    }

    public boolean atMost(BinaryExpr guard, boolean expected, int maximum) {
        Expression left = Nodes.unwrap(guard.getLeft());
        Expression right = Nodes.unwrap(guard.getRight());
        BinaryExpr.Operator sign = guard.getOperator();
        if (sign == BinaryExpr.Operator.EQUALS || sign == BinaryExpr.Operator.NOT_EQUALS) {
            return expected == (sign == BinaryExpr.Operator.EQUALS)
                    && (uniqueValue(left, right) || uniqueValue(right, left));
        }
        boolean onLeft = isCounter(left);
        if (!onLeft && !isCounter(right)) {
            return false;
        }
        right = onLeft ? right : left;
        boolean less = sign == BinaryExpr.Operator.LESS || sign == BinaryExpr.Operator.LESS_EQUALS;
        boolean greater = sign == BinaryExpr.Operator.GREATER || sign == BinaryExpr.Operator.GREATER_EQUALS;
        if (!less && !greater) {
            return false;
        }
        boolean upperBound = (less == onLeft) == expected;
        boolean inclusive = (sign == BinaryExpr.Operator.LESS_EQUALS || sign == BinaryExpr.Operator.GREATER_EQUALS) == expected;
        long value = numeric(right);
        long lower = ascending ? start : descendingLimit();
        if (upperBound && lower >= 0 && value >= 0) {
            if (partial) {
                return value == 0 && !inclusive;
            }
            return value <= lower || value - lower <= (inclusive ? maximum - 1L : maximum);
        }
        if (!ascending || upperBound) {
            return false;
        }
        if (right instanceof BinaryExpr arithmetic && arithmetic.getOperator() == BinaryExpr.Operator.MINUS
                && Nodes.unwrap(arithmetic.getLeft()).equals(bound) && stable(bound) && nonNegativeBound()) {
            long distance = numeric(arithmetic.getRight());
            return distance >= 0 && distance <= (inclusive ? maximum : maximum + 1L);
        }
        return false;
    }

    /** В частично заполненном int[] повториться могут только нули. */
    public boolean uniqueValue(Expression counterValue, Expression expected) {
        if (!usesCounter(counterValue) || !stable(expected)) {
            return false;
        }
        if (!partial) {
            return true;
        }
        return isCounter(counterValue) && (numeric(expected) > 0
                || expected instanceof BinaryExpr offset && offset.getOperator() == BinaryExpr.Operator.MINUS
                && Nodes.unwrap(offset.getLeft()).equals(bound) && numeric(offset.getRight()) == 1);
    }

    public long descendingLimit() {
        long end = numeric(bound);
        if (end < 0 || end == Long.MAX_VALUE) {
            return -1;
        }
        BinaryExpr test = loop instanceof ForStmt count ? count.getCompare().map(IterationIndex::comparison).orElse(null)
                : loop instanceof WhileStmt condition ? comparison(condition.getCondition()) : null;
        return test != null && test.getOperator() == BinaryExpr.Operator.GREATER
                ? end + 1 : end;
    }

    public boolean nonNegativeBound() {
        return ascending && start >= 0 || numeric(bound) >= 0
                || bound.isFieldAccessExpr() && bound.asFieldAccessExpr().getNameAsString().equals("length")
                || bound instanceof MethodCallExpr call && call.getNameAsString().equals("size");
    }

    public boolean usesCounter(Expression expression) {
        if (expression instanceof BinaryExpr arithmetic && (arithmetic.getOperator() == BinaryExpr.Operator.PLUS
                || arithmetic.getOperator() == BinaryExpr.Operator.MINUS)) {
            return isCounter(arithmetic.getLeft()) && numeric(arithmetic.getRight()) >= 0;
        }
        return isCounter(expression);
    }

    public boolean isCounter(Expression expression) {
        return LocalTypes.findDeclaration(expression).orElse(null) == counter;
    }

    public boolean stable(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (numeric(value) >= 0) {
            return true;
        }
        if (value instanceof BinaryExpr arithmetic) {
            boolean deterministic = switch (arithmetic.getOperator()) {
                case PLUS, MINUS, MULTIPLY, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT ->
                        numeric(arithmetic.getRight()) >= 0;
                case DIVIDE, REMAINDER -> numeric(arithmetic.getRight()) > 0;
                default -> false;
            };
            return deterministic && stable(arithmetic.getLeft());
        }
        if (value instanceof MethodCallExpr size && size.getNameAsString().equals("size")
                && size.getArguments().isEmpty() && size.getScope().isPresent()) {
            return stableSize(size.getScope().get());
        }
        if (value.isFieldAccessExpr() && value.asFieldAccessExpr().getNameAsString().equals("length")) {
            return outside(value.asFieldAccessExpr().getScope());
        }
        return outside(value) && LocalTypes.typeOf(value).filter(Set.of("int", "long", "short", "byte",
                "Integer", "Long", "Short", "Byte")::contains).isPresent();
    }

    public boolean outside(Expression value) {
        Node source = LocalTypes.findDeclaration(value).orElse(null);
        return source != null && !Nodes.isInside(source, loop) && !ConstantValues.isReassigned(source)
                && !(source.getParentNode().orElse(null) instanceof FieldDeclaration);
    }

    public boolean stableSize(Expression collection) {
        if (!LinearSources.isCollection(collection) || !outside(collection)) {
            return false;
        }
        Node declared = LocalTypes.aliasRoot(collection).orElse(null);
        if (declared == null) {
            return false;
        }
        for (NameExpr use : body.findAll(NameExpr.class)) {
            if (LocalTypes.aliasRoot(use).orElse(null) != declared) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (!(parent instanceof MethodCallExpr read) || read.getScope().orElse(null) != use
                    || !READ_ONLY.contains(read.getNameAsString())) {
                return false;
            }
        }
        return true;
    }

    public static long numeric(Expression expression) {
        return IterationBounds.nonNegative(expression);
    }
}
