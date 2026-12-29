package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.List;
import java.util.Optional;

/** У положительного limit последняя часть содержит весь остаток без дополнительного разбиения. */
public record SeparatedText(Expression input, int removed, Long limit) {
    public static SeparatedText of(MethodCallExpr method) {
        String name = method.getNameAsString();
        Expression receiver = method.getScope().orElse(null);
        int size = method.getArguments().size();
        if (receiver == null) {
            return null;
        }
        if (name.equals("lines") && size == 0 && LoggedText.string(receiver)) {
            return new SeparatedText(receiver, LineBreakPattern.BOTH, 0L);
        }
        boolean split = name.equals("split");
        if (!(split || name.equals("splitAsStream")) || size < 1 || size > 2) {
            return null;
        }
        Long limit = size == 2 ? ConstantOperations.number(method.getArgument(1)) : Long.valueOf(0);
        if (split && LoggedText.string(receiver)) {
            int removed = LogReplacement.removed(method.getArgument(0), true);
            return new SeparatedText(receiver, removed, limit);
        }
        MethodCallExpr compile = LogReplacement.compile(receiver);
        if (compile == null && !LibraryTypes.isType(receiver, "java.util.regex.Pattern")) {
            return null;
        }
        return new SeparatedText(method.getArgument(0), compile == null ? 0 : LogReplacement.compiledMask(compile), limit);
    }

    public boolean singleLine(Long index) {
        return removed == LineBreakPattern.BOTH && limit != null
                && (limit <= 0 || index != null && index >= 0 && index < limit - 1);
    }

    public static boolean splitPart(ArrayAccessExpr access) {
        Expression value = LocalTypes.initialExpression(access.getName());
        if (!(value instanceof MethodCallExpr method) || !method.getNameAsString().equals("split")
                || !LocalTypes.isolatedInitializer(value, access.getName())) {
            return false;
        }
        SeparatedText text = of(method);
        return text != null && text.singleLine(ConstantOperations.number(access.getIndex()));
    }

    public static Optional<List<Expression>> inputs(MethodCallExpr call) {
        SeparatedText text = of(call);
        return text == null ? Optional.empty() : Optional.of(text.singleLine(null) ? List.of() : List.of(text.input()));
    }
}
