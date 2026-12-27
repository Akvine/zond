package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.Set;

/** Ищет условия с коротким замыканием, в которых защитная проверка справа выполняется уже после доступа. */
public record LateIndexGuard(Node access, Expression sequence, Expression index, String size) {
    private static final Set<String> LISTS = Set.of("List", "LinkedList", "ArrayList", "Vector",
            "CopyOnWriteArrayList", "Stack", "AbstractList", "AbstractSequentialList");
    private static final Set<String> FAILURE = Set.of("IndexOutOfBoundsException", "ArrayIndexOutOfBoundsException",
            "StringIndexOutOfBoundsException", "RuntimeException", "Exception", "Throwable");

    public static void inspect(Review scan) {
        for (SourceFile source : scan.context().sources()) {
            for (ArrayAccessExpr access : source.nodesOf(ArrayAccessExpr.class)) {
                if (access.getIndex().isNameExpr() && access.getName().isNameExpr()) {
                    new LateIndexGuard(access, access.getName(), access.getIndex(), "").check(scan);
                }
            }
        }
        scan.calls("charAt", "codePointAt", "get").forEach(call -> {
            if (call.getArguments().size() == 1 && call.getArgument(0).isNameExpr()
                    && call.getScope().orElse(null) instanceof NameExpr name && hasOperator(call)) {
                boolean list = call.getNameAsString().equals("get");
                if (list ? LibraryTypes.matches(name, LISTS) : CharacterValue.readsString(call)) {
                    new LateIndexGuard(call, name, call.getArgument(0), list ? "size" : "length").check(scan);
                }
            }
        });
    }

    private static boolean hasOperator(Node site) {
        for (Node node = site; node != null; node = node.getParentNode().orElse(null)) {
            if (!(node instanceof Expression) || node instanceof LambdaExpr) {
                break;
            }
            if (node instanceof BinaryExpr test && logical(test)) {
                return true;
            }
        }
        return false;
    }

    private static boolean logical(BinaryExpr test) {
        return test.getOperator() == BinaryExpr.Operator.AND || test.getOperator() == BinaryExpr.Operator.OR;
    }

    private void check(Review scan) {
        for (Node node = access; node instanceof Expression && !(node instanceof LambdaExpr); ) {
            Node parent = node.getParentNode().orElse(null);
            if (parent instanceof BinaryExpr comparison && logical(comparison) && node == comparison.getLeft()
                    && Guards.implies(comparison.getRight(), comparison.getOperator() == BinaryExpr.Operator.AND,
                    (test, truth) -> bound(test, truth, false))) {
                if (!Guards.isProven(access, (test, truth) -> bound(test, truth, true), call -> false)
                        && !CodeContexts.isCaught(access, FAILURE)) {
                    scan.reportAt(access, "Проверка '" + comparison.getRight() + "' выполняется после чтения по индексу '"
                            + index + "'. Проверьте границы перед чтением с учётом порядка вычисления условия");
                }
                return;
            }
            node = parent;
        }
    }

    private boolean bound(Expression test, boolean truth, boolean preceding) {
        if (preceding && test instanceof MethodCallExpr empty && !truth && empty.getArguments().isEmpty()
                && empty.getNameAsString().equals("isEmpty") && empty.getScope().filter(this::sameSequence).isPresent()) {
            return Long.valueOf(0).equals(ConstantOperations.number(index));
        }
        if (!(test instanceof BinaryExpr check)) {
            return false;
        }
        BinaryExpr.Operator operator = truth ? check.getOperator() : ShiftBounds.negate(check.getOperator());
        Expression candidate = check.getLeft();
        if (!sameSize(check.getRight())) {
            if (!sameSize(candidate)) {
                return false;
            }
            candidate = check.getRight();
            operator = ShiftBounds.reverse(operator);
        }
        if (operator != BinaryExpr.Operator.LESS) {
            return false;
        }
        if (TextValues.same(index, candidate)) {
            return true;
        }
        Long offset = preceding ? ConstantOperations.number(index) : null;
        Long threshold = offset == null ? null : ConstantOperations.number(candidate);
        return threshold != null && offset >= 0 && threshold >= offset;
    }

    private boolean sameSize(Expression candidate) {
        Expression expression = LocalTypes.initialExpression(candidate);
        if (size.isEmpty()) {
            return expression instanceof FieldAccessExpr length && length.getNameAsString().equals("length")
                    && sameSequence(length.getScope());
        }
        return expression instanceof MethodCallExpr length && length.getNameAsString().equals(size)
                && length.getArguments().isEmpty() && length.getScope().filter(this::sameSequence).isPresent();
    }

    private boolean sameSequence(Expression other) {
        return TextValues.same(sequence, Nodes.unwrap(other));
    }
}
