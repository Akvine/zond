package ru.akvine.zond.rules.support.money;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.Review;

import java.math.BigDecimal;
import java.util.Set;

public final class DecimalInputs {
    private static final Set<String> INVALID = Set.of("NumberFormatException", "IllegalArgumentException",
            "RuntimeException", "Exception", "Throwable");
    private static final Set<String> SPECIAL = Set.of("NaN", "POSITIVE_INFINITY", "NEGATIVE_INFINITY");
    private static final Set<String> FLOATS = Set.of("float", "Float");

    private DecimalInputs() {
    }

    public static boolean exactLiteral(Expression input) {
        Expression value = DecimalValues.source(input);
        for (int step = 0; step < 5 && value instanceof UnaryExpr unary && sign(unary); step++) {
            value = DecimalValues.source(unary.getExpression());
        }
        if (!value.isDoubleLiteralExpr()) {
            return false;
        }
        String text = value.asDoubleLiteralExpr().getValue().replace("_", "");
        if (text.isEmpty() || text.length() > 128) {
            return false;
        }
        char suffix = text.charAt(text.length() - 1);
        boolean single = suffix == 'F' || suffix == 'f';
        if (single || suffix == 'd' || suffix == 'D') {
            text = text.substring(0, text.length() - 1);
        }
        try {
            // Конструктор здесь нужен, чтобы сравнить двоичное значение с исходной записью.
            double binary = single ? Float.parseFloat(text) : Double.parseDouble(text);
            // zond:ignore jr:26
            return Double.isFinite(binary) && new BigDecimal(binary).compareTo(new BigDecimal(text)) == 0;
        } catch (NumberFormatException unsupported) {
            return false;
        }
    }

    public static boolean sign(UnaryExpr expression) {
        return expression.getOperator() == UnaryExpr.Operator.MINUS || expression.getOperator() == UnaryExpr.Operator.PLUS;
    }

    public static boolean nonFinite(Expression input) {
        Expression value = DecimalValues.source(input);
        if (value instanceof UnaryExpr unary && sign(unary)) {
            value = DecimalValues.source(unary.getExpression());
        }
        if (SPECIAL.contains(LibrarySymbols.constantName(value))
                && (LibrarySymbols.constantOwner(value, "java.lang.Double")
                || LibrarySymbols.constantOwner(value, "java.lang.Float"))) {
            return true;
        }
        return DecimalValues.primitive(value) instanceof Double number && !Double.isFinite(number);
    }

    public static void invalid(Review scan) {
        if (!ProjectWords.hasAny(scan.context().sources(), Set.of("BigDecimal", "valueOf"))) {
            return;
        }
        scan.calls("valueOf").filter(DecimalInputs::valueOf).forEach(call -> check(scan, call, call.getArgument(0)));
        scan.context().sources().forEach(file -> file.nodesOf(ObjectCreationExpr.class).stream()
                .filter(object -> !object.getArguments().isEmpty() && object.getArguments().size() <= 2
                        && DecimalValues.construction(object))
                .forEach(object -> check(scan, object, object.getArgument(0))));
    }

    private static boolean valueOf(MethodCallExpr call) {
        return call.getArguments().size() == 1 && LibrarySymbols.on(call, DecimalValues.TYPE);
    }

    private static void check(Review scan, Node node, Expression argument) {
        if (CodeContexts.isCaught(node, INVALID) || unreachable(node)) {
            return;
        }
        if (nonFinite(argument)) {
            scan.report(node, "BigDecimal не допускает NaN и бесконечность. Проверьте конечность входного числа");
            return;
        }
        if (node instanceof ObjectCreationExpr && DecimalValues.primitive(argument) instanceof String text
                && text.length() <= 256) {
            try {
                new BigDecimal(text);
            } catch (NumberFormatException invalid) {
                scan.report(node, "Константа не соответствует синтаксису BigDecimal. Проверьте разделитель, "
                        + "экспоненту и отсутствие пробелов");
            }
        }
    }

    public static void widened(Review scan) {
        scan.calls("valueOf").filter(DecimalInputs::valueOf).filter(call -> !unreachable(call))
                .filter(call -> changesDecimal(call.getArgument(0)))
                .forEach(call -> scan.report(call, "После расширения float до double BigDecimal.valueOf "
                        + "сохраняет дополнительные цифры. Для сохранения десятичной записи используйте "
                        + "исходную строку или Float.toString"));
    }

    private static boolean changesDecimal(Expression argument) {
        Object raw = DecimalValues.primitive(argument);
        if (!(raw instanceof Double number) || !Double.isFinite(number)) {
            return false;
        }
        Expression source = DecimalValues.source(argument);
        if (source instanceof UnaryExpr unary && sign(unary)) {
            source = DecimalValues.source(unary.getExpression());
        }
        if (LibrarySymbols.constantOwner(source, "java.lang.Float")
                && Set.of("MIN_VALUE", "MIN_NORMAL", "MAX_VALUE").contains(LibrarySymbols.constantName(source))) {
            return false;
        }
        if (LocalTypes.typeOf(argument).filter(FLOATS::contains).isEmpty()
                && LocalTypes.typeOf(source).filter(FLOATS::contains).isEmpty()
                && !(source.isDoubleLiteralExpr() && isFloat(source.asDoubleLiteralExpr().getValue()))) {
            return false;
        }
        float single = number.floatValue();
        return Float.isFinite(single) && BigDecimal.valueOf((double) single)
                .compareTo(new BigDecimal(Float.toString(single))) != 0;
    }

    private static boolean isFloat(String text) {
        return text.endsWith("f") || text.endsWith("F");
    }

    private static boolean unreachable(Node node) {
        return Nodes.enclosingCallable(node).filter(root -> ConstantValues.isUnreachable(node, root)).isPresent();
    }
}
