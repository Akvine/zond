package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Привязывает параметры к сообщению логгера, разделяя маркер, значения полей, аргументы и причину. */
public record LogBindings(Expression message, List<Expression> arguments, List<Field> fields, Expression cause,
                          boolean slf4j, boolean spreadUnknown) {
    public record Field(String label, Expression value) {
    }

    private static final Set<String> LEVELS = Set.of("atTrace", "atDebug", "atInfo", "atWarn", "atError", "atLevel");
    private static final Set<String> STEPS = Set.of("addArgument", "addKeyValue", "addMarker", "setCause", "setMessage");
    private static final int MAX_STEPS = 64;
    private static final int LABEL_SIZE = 96;

    public static Optional<LogBindings> of(MethodCallExpr call) {
        return of(call, MessageArguments.LOCAL);
    }

    public static Optional<LogBindings> of(MethodCallExpr call, MessageArguments context) {
        if (Loggers.isLogCall(call)) {
            return Optional.of(direct(call, context));
        }
        if (!call.getNameAsString().equals("log")) {
            return Optional.empty();
        }
        List<MethodCallExpr> steps = new ArrayList<>();
        Expression receiver = call.getScope().orElse(null);
        while (receiver instanceof MethodCallExpr step && steps.size() < MAX_STEPS) {
            if (LEVELS.contains(step.getNameAsString())) {
                if (step.getScope().filter(Loggers::isLogger).isEmpty()) {
                    return Optional.empty();
                }
                Collections.reverse(steps);
                return Optional.of(fluent(call, steps, context));
            }
            if (!STEPS.contains(step.getNameAsString())) {
                break;
            }
            steps.add(step);
            receiver = step.getScope().orElse(null);
        }
        return Optional.empty();
    }

    public static LogBindings direct(MethodCallExpr call, MessageArguments context) {
        List<Expression> inputs = call.getArguments();
        boolean slf4j = Loggers.isSlf4j(call);
        int start = !inputs.isEmpty() && marker(inputs.getFirst()) ? 1 : 0;
        Expression message = inputs.size() > start ? inputs.get(start) : null;
        List<Expression> args = new ArrayList<>();
        boolean unknown = context.collect(inputs, start + 1, args);
        return new LogBindings(message, args, List.of(), cause(args), slf4j, unknown);
    }

    public static LogBindings fluent(MethodCallExpr call, List<MethodCallExpr> steps, MessageArguments context) {
        List<Field> fields = new ArrayList<>();
        List<Expression> args = new ArrayList<>();
        Expression message = null;
        Expression cause = null;
        for (MethodCallExpr step : steps) {
            List<Expression> values = step.getArguments();
            if (values.isEmpty()) {
                continue;
            }
            switch (step.getNameAsString()) {
                case "addKeyValue" -> {
                    if (values.size() == 2) {
                        fields.add(new Field(text(values.getFirst()).orElse(""), values.getLast()));
                    }
                }
                case "addArgument" -> args.add(values.getFirst());
                case "setMessage" -> message = values.getFirst();
                case "setCause" -> cause = values.getFirst();
                default -> {
                    // addMarker не занимает позицию в сообщении.
                }
            }
        }
        if (!call.getArguments().isEmpty()) {
            message = call.getArgument(0);
        }
        boolean unknown = context.collect(call.getArguments(), 1, args);
        return new LogBindings(message, args, fields, cause == null ? cause(args) : cause, true, unknown);
    }

    public static boolean marker(Expression value) {
        return LocalTypes.typeOf(value).filter("Marker"::equals).isPresent()
                || value instanceof MethodCallExpr method && method.getNameAsString().equals("getMarker")
                && MethodCalls.isStaticCallOn(method, "org.slf4j.MarkerFactory");
    }

    public static Expression cause(List<Expression> args) {
        if (args.isEmpty()) {
            return null;
        }
        Expression last = args.getLast();
        if (LocalTypes.typeOf(last).filter(LogBindings::throwable).isPresent()
                || last.isObjectCreationExpr() && throwable(last.asObjectCreationExpr().getType().getNameAsString())) {
            return args.removeLast();
        }
        return null;
    }

    public static boolean throwable(String type) {
        return type.endsWith("Exception") || type.equals("Throwable") || type.equals("Error")
                || type.endsWith("AssertionError");
    }

    public static Optional<String> text(Expression value) {
        return MessageArguments.LOCAL.template(value);
    }

    /** Для неизвестного шаблона сохраняем все потенциально отображаемые параметры. */
    public List<Field> rendered() {
        return rendered(null);
    }

    public List<Field> rendered(String knownTemplate) {
        List<Field> result = new ArrayList<>(fields);
        if (message == null) {
            return result;
        }
        result.add(new Field("", message));
        if (arguments.isEmpty()) {
            return result;
        }
        String pattern = knownTemplate != null ? knownTemplate : text(message).orElse(null);
        int from = 0;
        for (Expression argument : arguments) {
            int position = pattern == null ? -1 : next(pattern, from);
            if (position < 0 && pattern != null && slf4j) {
                break;
            }
            String label = position < 0 ? "" : pattern.substring(Math.max(from, position - LABEL_SIZE), position);
            result.add(new Field(label, argument));
            if (position >= 0) {
                from = position + 2;
            }
        }
        return result;
    }

    public static int next(String pattern, int from) {
        for (int index = pattern.indexOf("{}", from); index >= 0; index = pattern.indexOf("{}", index + 2)) {
            if (index == 0 || pattern.charAt(index - 1) != '\\'
                    || index > 1 && pattern.charAt(index - 2) == '\\') {
                return index;
            }
        }
        return -1;
    }
}
