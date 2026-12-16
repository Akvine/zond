package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ForStmt;

import java.util.Optional;

/** Сопоставляет индекс со смещением и проверку длины на пути к обращению. */
public record InclusiveArrayBound(Node array, Node index, long offset) {
    public record Term(Expression base, long offset) {
    }

    public static boolean permitsEnd(ArrayAccessExpr access) {
        Term subscript = term(access.getIndex());
        if (!subscript.base().isNameExpr() || subscript.offset() < 0) {
            return false;
        }
        Node index = LocalTypes.findDeclaration(subscript.base()).orElse(null);
        Node array = LocalTypes.findDeclaration(access.getName()).orElse(null);
        if (!stable(array) || !local(index)) {
            return false;
        }
        InclusiveArrayBound bound = new InclusiveArrayBound(array, index, subscript.offset());
        return Guards.isProven(access, bound::inclusive, call -> false)
                && !Guards.isProven(access, bound::excludesEnd, call -> false)
                && bound.unchangedIndex(access);
    }

    public static boolean local(Node node) {
        return node instanceof Parameter || node instanceof VariableDeclarator variable
                && variable.getParentNode().filter(FieldDeclaration.class::isInstance).isEmpty();
    }

    public static boolean stable(Node node) {
        return local(node) ? !ConstantValues.isReassigned(node)
                : node instanceof VariableDeclarator field
                && field.getParentNode().orElse(null) instanceof FieldDeclaration declaration && declaration.isFinal();
    }

    public boolean unchangedIndex(ArrayAccessExpr access) {
        if (!ConstantValues.isReassigned(index)) {
            return true;
        }
        // Инкремент счётчика в заголовке выполняется до следующей проверки условия.
        Optional<ForStmt> enclosing = access.findAncestor(ForStmt.class);
        if (enclosing.isEmpty() || !Nodes.isInside(index, enclosing.get())) {
            return false;
        }
        ForStmt loop = enclosing.get();
        return loop.getUpdate().size() == 1 && loop.getUpdate().get(0) instanceof UnaryExpr update
                && (update.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT
                || update.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT)
                && sameIndex(update.getExpression())
                && loop.getBody().findAll(AssignExpr.class).stream().noneMatch(write -> sameIndex(write.getTarget()))
                && loop.getBody().findAll(UnaryExpr.class).stream().noneMatch(change ->
                switch (change.getOperator()) {
                    case POSTFIX_INCREMENT, PREFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_DECREMENT ->
                            sameIndex(change.getExpression());
                    default -> false;
                });
    }

    public static Term term(Expression value) {
        Expression simple = Nodes.unwrap(value);
        if (simple instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.PLUS
                || binary.getOperator() == BinaryExpr.Operator.MINUS)) {
            Expression left = Nodes.unwrap(binary.getLeft());
            Expression right = Nodes.unwrap(binary.getRight());
            if (right.isIntegerLiteralExpr()) {
                long n = right.asIntegerLiteralExpr().asNumber().longValue();
                return new Term(left, binary.getOperator() == BinaryExpr.Operator.PLUS ? n : -n);
            }
            if (binary.getOperator() == BinaryExpr.Operator.PLUS && left.isIntegerLiteralExpr()) {
                return new Term(right, left.asIntegerLiteralExpr().asNumber().longValue());
            }
        }
        return new Term(simple, 0);
    }

    public boolean inclusive(Expression test, boolean truth) {
        return compareAtEnd(test, truth, true);
    }

    public boolean excludesEnd(Expression test, boolean truth) {
        return compareAtEnd(test, truth, false);
    }

    // Для a[i + k] первая неверная позиция соответствует i = a.length - k.
    // Подставляем её в проверку i + p < a.length + q, сокращаем длину массива.
    public boolean compareAtEnd(Expression test, boolean truth, boolean upperBound) {
        if (!(test instanceof BinaryExpr comparison)) {
            return false;
        }
        BinaryExpr.Operator op = truth ? comparison.getOperator() : ShiftBounds.negate(comparison.getOperator());
        Term variable = term(comparison.getLeft());
        Term limit = term(comparison.getRight());
        if (!sameIndex(variable.base())) {
            if (!sameIndex(limit.base())) {
                return false;
            }
            Term original = variable;
            variable = limit;
            limit = original;
            op = ShiftBounds.reverse(op);
        }
        Term length = resolveLength(limit);
        if (!(length.base() instanceof FieldAccessExpr field) || !field.getNameAsString().equals("length")
                || LocalTypes.findDeclaration(field.getScope()).orElse(null) != array) {
            return false;
        }
        long left = variable.offset() - offset;
        long right = length.offset();
        return switch (op) {
            case LESS -> (left < right) == upperBound;
            case LESS_EQUALS -> (left <= right) == upperBound;
            case GREATER -> !upperBound && left <= right;
            case GREATER_EQUALS -> !upperBound && left < right;
            case EQUALS -> !upperBound && left != right;
            case NOT_EQUALS -> !upperBound && left == right;
            default -> false;
        };
    }

    // Сохраняем суммарное смещение в цепочках вида n = a.length, last = n - 1.
    public static Term resolveLength(Term limit) {
        Term current = limit;
        for (int step = 0; step < 8 && current.base().isNameExpr(); step++) {
            Term previous = LocalTypes.stableLocal(current.base()).flatMap(VariableDeclarator::getInitializer)
                    .map(InclusiveArrayBound::term).orElse(null);
            if (previous == null) {
                break;
            }
            current = new Term(previous.base(), previous.offset() + current.offset());
        }
        return current;
    }

    public boolean sameIndex(Expression value) {
        return LocalTypes.findDeclaration(value).orElse(null) == index;
    }
}
