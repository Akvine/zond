package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RegexFacts;

/** Десятичное поле преобразуется в строку в заданной системе счисления и, возможно, дополняется цифрами. */
public record NumericGroupFormat(int radix, int padding, int decimalDigits) {
    public static NumericGroupFormat read(Expression expression, VariableDeclarator element, int radix) {
        if (!(Nodes.unwrap(expression) instanceof MethodCallExpr call)) {
            return null;
        }
        int width = 0;
        MethodCallExpr format = call;
        if (NumericPadding.isPad(call)) {
            Long size = ConstantOperations.number(call.getArgument(1));
            String pad = NumericPadding.padding(call.getArgument(2));
            if (size == null || size < 0 || size > Long.SIZE || pad.length() != 1
                    || Character.digit(pad.charAt(0), radix) < 0
                    || !(Nodes.unwrap(call.getArgument(0)) instanceof MethodCallExpr inner)) {
                return null;
            }
            width = size.intValue();
            format = inner;
        }
        if (base(format) != radix || !(Nodes.unwrap(format.getArgument(0)) instanceof MethodCallExpr parse)
                || parse.getArguments().size() != 1 || !NumberParsers.matches(parse)
                || LocalTypes.findDeclaration(parse.getArgument(0)).orElse(null) != element) {
            return null;
        }
        int digits = NumericText.safeDigits(parse);
        return digits == Integer.MAX_VALUE ? null : new NumericGroupFormat(radix, width, Math.min(digits, 18));
    }

    public static int base(MethodCallExpr format) {
        if (format.getArguments().isEmpty() || !LibrarySymbols.on(format, "java.lang.Integer")
                && !LibrarySymbols.on(format, "java.lang.Long")) {
            return 0;
        }
        if (format.getArguments().size() == 2 && format.getNameAsString().equals("toString")) {
            Long radix = ConstantOperations.number(format.getArgument(1));
            return radix == null ? 0 : radix.intValue();
        }
        if (format.getArguments().size() != 1) {
            return 0;
        }
        return switch (format.getNameAsString()) {
            case "toBinaryString" -> 2;
            case "toOctalString" -> 8;
            case "toHexString" -> 16;
            case "toString" -> 10;
            default -> 0;
        };
    }

    public boolean fits(RegexFacts.Facts facts, int available) {
        int digits = facts.runs().longest();
        if (facts.length() == 0 || !facts.fields().complete() || digits < 1 || digits > decimalDigits) {
            return false;
        }
        // Три десятичные цифры могут занять десять бит даже при дополнении до восьми.
        long maximum = 0;
        for (int i = 0; i < digits; i++) {
            maximum = maximum * 10 + 9;
        }
        int width = Math.max(padding, Long.toString(maximum, radix).length());
        return (facts.maximumSeparators() + 1L) * width <= available;
    }
}
