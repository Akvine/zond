package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

/** Различает перенос всего предыдущего результата и чтение отдельной части (length, substring и т. п.). */
public final class StringGrowth {
    private static final int MAX_PARTS = 32;

    private StringGrowth() {
    }

    public static boolean copies(Expression input, Node accumulator, boolean string) {
        Expression value = Nodes.unwrap(input);
        if (value.isConditionalExpr()) {
            return copies(value.asConditionalExpr().getThenExpr(), accumulator, string)
                    || copies(value.asConditionalExpr().getElseExpr(), accumulator, string);
        }
        List<Expression> parts = new ArrayList<>();
        if (value instanceof BinaryExpr plus && plus.getOperator() == BinaryExpr.Operator.PLUS) {
            flatten(plus, parts, MAX_PARTS);
            if (!string && parts.stream().noneMatch(StringGrowth::text)) {
                return false;
            }
        } else if (value instanceof MethodCallExpr call) {
            if (call.getNameAsString().equals("concat") && call.getArguments().size() == 1
                    && call.getScope().isPresent() && string) {
                parts.add(call.getScope().orElseThrow());
                parts.add(call.getArgument(0));
            } else if (call.getNameAsString().equals("join") && call.getArguments().size() >= 3
                    && LibrarySymbols.on(call, "java.lang.String")) {
                parts.addAll(call.getArguments().subList(1, call.getArguments().size()));
            } else if (!builder(call, parts)) {
                return false;
            }
        }
        boolean contains = false;
        int useful = 0;
        for (Expression part : parts) {
            if (!empty(part)) {
                useful++;
                contains |= LocalTypes.aliasRoot(part).orElse(null) == accumulator;
            }
        }
        return contains && useful > 1;
    }

    public static void flatten(Expression input, List<Expression> parts, int budget) {
        if (budget <= 0 || parts.size() >= MAX_PARTS) {
            return;
        }
        Expression current = Nodes.unwrap(input);
        if (current instanceof BinaryExpr plus && plus.getOperator() == BinaryExpr.Operator.PLUS) {
            flatten(plus.getLeft(), parts, budget - 1);
            flatten(plus.getRight(), parts, budget - 1);
        } else {
            parts.add(current);
        }
    }

    /** Новый буфер на каждом шаге тоже копирует уже собранную строку. */
    public static boolean builder(MethodCallExpr call, List<Expression> parts) {
        if (!call.getNameAsString().equals("toString") || !call.getArguments().isEmpty()) {
            return false;
        }
        Expression base = call.getScope().map(Nodes::unwrap).orElse(null);
        while (base instanceof MethodCallExpr append && parts.size() < MAX_PARTS
                && append.getNameAsString().equals("append") && append.getArguments().size() == 1) {
            parts.add(append.getArgument(0));
            base = append.getScope().map(Nodes::unwrap).orElse(null);
        }
        if (!(base instanceof ObjectCreationExpr creation)
                || !LibraryTypes.compatible(creation.getType(), "java.lang.StringBuilder")
                && !LibraryTypes.compatible(creation.getType(), "java.lang.StringBuffer")) {
            return false;
        }
        if (creation.getArguments().size() == 1 && !creation.getArgument(0).isIntegerLiteralExpr()) {
            parts.add(creation.getArgument(0));
        }
        return true;
    }

    public static boolean text(Expression part) {
        Expression value = Nodes.unwrap(part);
        return value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()
                || LibraryTypes.declared(value).filter(type -> LibraryTypes.compatible(type, "java.lang.String")).isPresent();
    }

    public static boolean empty(Expression part) {
        Expression value = Nodes.unwrap(part);
        return value.isStringLiteralExpr() && value.asStringLiteralExpr().asString().isEmpty();
    }
}
