package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.FactoryInputs;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.List;

/** Разделитель участвует со второго элемента, обрамление не переносится через merge. */
public final class JoinerContents {
    private static final int MAX_DEPTH = 6;
    private static final int MAX_EVENTS = 256;
    private int remaining = MAX_EVENTS;

    public record Joined(List<Expression> parts, boolean possible, boolean certain, boolean conditional) {
    }

    public static boolean join(MethodCallExpr call) {
        return call.getNameAsString().equals("join") && !call.getArguments().isEmpty()
                && LibrarySymbols.on(call, "java.lang.String");
    }

    public static TextSnapshot joined(MethodCallExpr call) {
        List<Expression> inputs = call.getArguments();
        if (inputs.size() == 1) {
            return new TextSnapshot(List.of(), false);
        }
        if (inputs.size() == 2 && single(inputs.get(1), call)) {
            return new TextSnapshot(List.of(inputs.get(1)), false);
        }
        return new TextSnapshot(inputs, false);
    }

    public static boolean single(Expression value, MethodCallExpr call) {
        Expression initial = LocalTypes.initialExpression(value);
        if (initial.isStringLiteralExpr() || initial.isTextBlockLiteralExpr()
                || LocalTypes.typeOf(value).filter("String"::equals).isPresent()) {
            return true;
        }
        if (initial instanceof MethodCallExpr list) {
            if (list.getNameAsString().equals("of") && LibrarySymbols.on(list, "java.util.List")) {
                return FactoryInputs.arguments(list).values().size() <= 1;
            }
            if (LibrarySymbols.on(list, "java.util.Collections")
                    && (list.getNameAsString().equals("emptyList") || list.getNameAsString().equals("singletonList"))) {
                return true;
            }
        }
        FactoryInputs array = FactoryInputs.array(value, call, call);
        return array != null && array.values().size() <= 1;
    }

    public TextSnapshot snapshot(ObjectCreationExpr creation, List<MethodCallExpr> history, Expression site, boolean fixed) {
        Joined output = read(creation, history, site, 0, fixed);
        return output == null ? null : new TextSnapshot(output.parts(), output.conditional());
    }

    public Joined read(ObjectCreationExpr creation, List<MethodCallExpr> history, Expression site, int depth, boolean fixed) {
        if (depth >= MAX_DEPTH || history == null || creation.getArguments().isEmpty()
                || (remaining -= history.size()) < 0) {
            return null;
        }
        List<Expression> parts = new ArrayList<>();
        List<Expression> emptyValues = new ArrayList<>();
        int maximum = 0;
        int minimum = 0;
        boolean customEmpty = false;
        boolean uncertain = false;
        for (MethodCallExpr call : history) {
            if (call.getArguments().size() != 1) {
                continue;
            }
            Expression argument = call.getArgument(0);
            boolean conditional = !fixed && Branches.isConditionalBefore(call, site);
            uncertain |= conditional;
            switch (call.getNameAsString()) {
                case "add" -> {
                    parts.add(argument);
                    maximum++;
                    if (!conditional) {
                        minimum++;
                    }
                }
                case "setEmptyValue" -> {
                    if (!conditional) {
                        customEmpty = true;
                        emptyValues.clear();
                    }
                    emptyValues.add(argument);
                }
                case "merge" -> {
                    ObjectCreationExpr source = BuilderHistory.origin(argument);
                    if (source == null) {
                        parts.add(argument);
                        uncertain = true;
                        maximum++;
                        continue;
                    }
                    Joined nested = read(source, BuilderHistory.before(source, argument), argument, depth + 1, false);
                    if (nested == null) {
                        return null;
                    }
                    parts.addAll(nested.parts());
                    uncertain |= nested.conditional();
                    if (nested.possible()) {
                        maximum++;
                    }
                    if (nested.certain() && !conditional) {
                        minimum++;
                    }
                }
                default -> {
                    return null;
                }
            }
        }
        if (maximum >= 2) {
            parts.add(creation.getArgument(0));
        }
        if (depth == 0) {
            if (minimum == 0) {
                parts.addAll(emptyValues);
            }
            if ((maximum > 0 || !customEmpty) && creation.getArguments().size() == 3) {
                parts.add(creation.getArgument(1));
                parts.add(creation.getArgument(2));
            }
        }
        return new Joined(parts, maximum > 0, minimum > 0, uncertain);
    }
}
