package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.text.SwitchValues;

import java.util.Map;
import java.util.Set;

/** Объединяет только эквивалентные парсеры. Упаковка примитива через valueOf не читает текст. */
public final class NumberParsers {
    public static final Set<String> HANDLING_EXCEPTIONS = Set.of(
            "NumberFormatException", "IllegalArgumentException", "RuntimeException", "Exception", "Throwable");
    public static final Set<String> NULL_EXCEPTIONS = Set.of(
            "NullPointerException", "RuntimeException", "Exception", "Throwable");

    private static final Map<String, String> PARSERS = Map.of(
            "parseInt", "Integer", "parseLong", "Long", "parseDouble", "Double", "parseFloat", "Float",
            "parseShort", "Short", "parseByte", "Byte", "parseUnsignedInt", "Integer", "parseUnsignedLong", "Long");
    private static final Map<String, String> BOXES = Map.of(
            "Integer", "parseInt", "Long", "parseLong", "Double", "parseDouble", "Float", "parseFloat",
            "Short", "parseShort", "Byte", "parseByte");
    private static final Set<String> SLICES = Set.of("parseInt", "parseLong", "parseUnsignedInt", "parseUnsignedLong");
    private static final Set<String> FLOATING = Set.of("parseFloat", "parseDouble");

    private NumberParsers() {
    }

    public static boolean matches(MethodCallExpr call) {
        String method = call.getNameAsString();
        int count = call.getArguments().size();
        if (count < 1) {
            return false;
        }
        String wrapper = PARSERS.get(method);
        if (wrapper != null) {
            return (count == 1 || count == 2 && !FLOATING.contains(method) || count == 4 && SLICES.contains(method))
                    && LibrarySymbols.on(call, "java.lang." + wrapper);
        }
        if (!method.equals("valueOf") && !method.equals("decode")) {
            return false;
        }
        String kind = boxed(call);
        if (kind.isEmpty()) {
            return false;
        }
        if (method.equals("decode")) {
            return count == 1 && !FLOATING.contains(kind);
        }
        return count == 2 && !FLOATING.contains(kind) || count == 1 && stringInput(call.getArgument(0));
    }

    private static String boxed(MethodCallExpr call) {
        if (call.getScope().isPresent()) {
            Expression scope = Nodes.unwrap(call.getScope().orElseThrow());
            String owner = scope.isNameExpr() ? scope.asNameExpr().getNameAsString()
                    : scope.isFieldAccessExpr() ? scope.asFieldAccessExpr().getNameAsString() : "";
            String kind = BOXES.get(owner);
            return kind != null && LibrarySymbols.on(call, "java.lang." + owner) ? kind : "";
        }
        String kind = "";
        for (Map.Entry<String, String> entry : BOXES.entrySet()) {
            if (LibrarySymbols.on(call, "java.lang." + entry.getKey())) {
                if (!kind.isEmpty()) {
                    return "";
                }
                kind = entry.getValue();
            }
        }
        return kind;
    }

    public static boolean stringInput(Expression expression) {
        return stringInput(expression, 8);
    }

    public static boolean stringInput(Expression expression, int depth) {
        if (depth <= 0) {
            return false;
        }
        Expression value = Nodes.unwrap(expression);
        if (value.isStringLiteralExpr() || value.isTextBlockLiteralExpr() || value.isNullLiteralExpr()) {
            return true;
        }
        if (value.isConditionalExpr() && stringInput(value.asConditionalExpr().getThenExpr(), depth - 1)
                && stringInput(value.asConditionalExpr().getElseExpr(), depth - 1)) {
            return true;
        }
        if (value.isSwitchExpr() && SwitchValues.returnsText(value.asSwitchExpr())) {
            return true;
        }
        if (LocalTypes.typeOf(value).filter("String"::equals).isPresent()
                && LibraryTypes.compatible(value, "String", "java.lang.String")) {
            return true;
        }
        if (value.isMethodCallExpr()) {
            MethodCallExpr call = value.asMethodCallExpr();
            String method = call.getNameAsString();
            if (NumericPredicates.textFieldRead(call)
                    || method.equals("valueOf") && LibrarySymbols.on(call, "java.lang.String")
                    || (method.equals("toString") || method.equals("toUnsignedString"))
                    && (LibrarySymbols.on(call, "java.lang.Integer") || LibrarySymbols.on(call, "java.lang.Long"))) {
                return true;
            }
        }
        return NumericText.literal(value).isPresent();
    }

    public static String kind(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (name.equals("valueOf")) {
            return boxed(call);
        }
        if (name.equals("decode")) {
            String type = boxed(call);
            return type.isEmpty() ? "" : "decode" + type.substring("parse".length());
        }
        return name;
    }

    /** Для перегрузок CharSequence JDK проверяет ссылку до обращения к символам. */
    public static boolean nullThrowsNpe(MethodCallExpr call) {
        String kind = kind(call);
        return FLOATING.contains(kind) || kind.startsWith("decode") || call.getArguments().size() == 4;
    }

    public static boolean unsigned(MethodCallExpr call) {
        return call.getNameAsString().startsWith("parseUnsigned");
    }

    /** Два вызова проверяют один формат только при совпадении типа, знака, системы счисления и среза. */
    public record Contract(String kind, int radix, int begin, int end) {
    }

    public static Contract contract(MethodCallExpr call) {
        int size = call.getArguments().size();
        if (size == 1) {
            return new Contract(kind(call), 10, -1, -1);
        }
        if (size != 2 && size != 4) {
            return null;
        }
        Long radix = ConstantOperations.number(call.getArgument(size - 1));
        if (radix == null || radix < Character.MIN_RADIX || radix > Character.MAX_RADIX) {
            return null;
        }
        if (size == 2) {
            return new Contract(kind(call), radix.intValue(), -1, -1);
        }
        // Перегрузка CharSequence принимает также изменяемые буферы.
        if (LocalTypes.typeOf(call.getArgument(0)).filter("String"::equals).isEmpty()) {
            return null;
        }
        Long begin = ConstantOperations.number(call.getArgument(1));
        Long end = ConstantOperations.number(call.getArgument(2));
        if (begin == null || end == null || begin < 0 || end <= begin || end > Integer.MAX_VALUE) {
            return null;
        }
        return new Contract(kind(call), radix.intValue(), begin.intValue(), end.intValue());
    }

    public static String limit(MethodCallExpr call) {
        return kind(call).equals("parseUnsignedLong") ? Long.toUnsignedString(-1L)
                : Long.toString(NumericText.maximum(call));
    }
}
