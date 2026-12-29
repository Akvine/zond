package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.List;
import java.util.Optional;

/** Фрагменты значения в точке его преобразования в текст, общие для правил журнала и конфиденциальности. */
public record TextSnapshot(List<Expression> inputs, boolean conditional) {
    public static Optional<TextSnapshot> method(MethodCallExpr call) {
        if (JoinerContents.join(call)) {
            return Optional.of(JoinerContents.joined(call));
        }
        if (call.getScope().isEmpty()) {
            return Optional.empty();
        }
        return switch (call.getNameAsString()) {
            case "toString" -> call.getArguments().isEmpty() ? of(call.getScope().get(), call, null) : Optional.empty();
            case "substring", "subSequence" -> of(call.getScope().get(), call, call);
            default -> BuilderHistory.writes(call) ? of(call, call, null) : Optional.empty();
        };
    }

    public static Optional<TextSnapshot> of(Expression value, Expression observation, MethodCallExpr slice) {
        ObjectCreationExpr creation = BuilderHistory.origin(value);
        if (creation == null) {
            return Optional.empty();
        }
        List<MethodCallExpr> history = BuilderHistory.before(creation, observation);
        if (history == null) {
            return Optional.empty();
        }
        if (BuilderPaths.needed(creation, history, observation)) {
            TextSnapshot result = new BuilderPaths(observation).evaluate(creation, history, observation, slice);
            if (result != null) {
                return Optional.of(result);
            }
        }
        return Optional.ofNullable(read(creation, history, observation, slice, false));
    }

    public static TextSnapshot read(ObjectCreationExpr creation, List<MethodCallExpr> history, Expression observation,
                                    MethodCallExpr slice, boolean fixed) {
        if (creation.getType().getNameAsString().equals("StringJoiner")) {
            return new JoinerContents().snapshot(creation, history, observation, fixed);
        }
        return new BuilderContents(creation).snapshot(history, observation, slice, fixed);
    }
}
