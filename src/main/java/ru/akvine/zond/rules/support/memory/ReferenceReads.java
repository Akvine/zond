package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;

/** Успешный get() не фиксирует результат последующего чтения WeakReference или SoftReference. */
public final class ReferenceReads {
    private ReferenceReads() {
    }

    public static void inspect(Review scan) {
        scan.calls("get").filter(call -> call.getArguments().isEmpty() && call.getScope().isPresent())
                .filter(ReferenceReads::dereferenced).filter(ReferenceReads::clearable)
                .filter(call -> Guards.guardedByBranch(call, (test, truth) -> guards(test, truth, call)))
                .forEach(call -> scan.report(call, "После проверки ссылка может быть очищена. Сохраните "
                        + "результат первого get() в локальную переменную и используйте проверенное значение"));
    }

    private static boolean clearable(MethodCallExpr call) {
        Expression receiver = call.getScope().orElseThrow();
        return LibraryTypes.declared(receiver).filter(type -> switch (LocalTypes.typeName(type)) {
            case "WeakReference", "SoftReference", "Reference" ->
                    LibraryTypes.isType(type, "java.lang.ref." + LocalTypes.typeName(type));
            default -> false;
        }).isPresent();
    }

    private static boolean dereferenced(MethodCallExpr get) {
        Node value = get;
        while (value.getParentNode().orElse(null) instanceof Expression parent
                && (parent.isEnclosedExpr() || parent.isCastExpr())) {
            value = parent;
        }
        Node parent = value.getParentNode().orElse(null);
        return parent instanceof MethodCallExpr use && use.getScope().orElse(null) == value
                || parent instanceof FieldAccessExpr field && field.getScope() == value
                || parent instanceof ArrayAccessExpr array && array.getName() == value
                || parent instanceof MethodReferenceExpr reference && reference.getScope() == value;
    }

    private static boolean guards(Expression test, boolean truth, MethodCallExpr get) {
        if (test instanceof BinaryExpr relation
                && relation.getOperator() == (truth ? BinaryExpr.Operator.NOT_EQUALS : BinaryExpr.Operator.EQUALS)) {
            return relation.getRight().isNullLiteralExpr() && read(relation.getLeft(), get)
                    || relation.getLeft().isNullLiteralExpr() && read(relation.getRight(), get);
        }
        return test instanceof MethodCallExpr check && check.getArguments().size() == 1
                && check.getNameAsString().equals(truth ? "nonNull" : "isNull")
                && LibrarySymbols.qualified(check, "java.util.Objects") && read(check.getArgument(0), get);
    }

    private static boolean read(Expression expression, MethodCallExpr get) {
        return ReferenceOrigins.source(expression) instanceof MethodCallExpr prior && prior != get
                && prior.getNameAsString().equals("get") && prior.getArguments().isEmpty()
                && ReferenceOrigins.sameReceiver(prior, get);
    }
}
