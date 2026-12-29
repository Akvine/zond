package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Привязывает параметры к сообщению логгера, разделяя маркер, значения полей, аргументы и причину. */
public record LogBindings(Expression message, List<Expression> arguments, List<Field> fields, Expression cause,
                          boolean slf4j, boolean spreadUnknown, boolean enabled, List<LogBindings> alternatives) {
    public LogBindings(Expression message, List<Expression> arguments, List<Field> fields, Expression cause,
                       boolean slf4j, boolean spreadUnknown, boolean enabled) {
        this(message, arguments, fields, cause, slf4j, spreadUnknown, enabled, List.of());
    }

    public List<LogBindings> choices() {
        return alternatives.isEmpty() ? List.of(this) : alternatives;
    }

    public record Field(String label, Expression value) {
    }

    private static final int LABEL_SIZE = 96;

    public static Optional<LogBindings> of(MethodCallExpr call) {
        return of(call, MessageArguments.LOCAL);
    }

    public static Optional<LogBindings> of(MethodCallExpr call, MessageArguments context) {
        if (Loggers.isLogCall(call)) {
            return Optional.of(direct(call, context));
        }
        return LogEvent.of(call, context).map(event -> fluent(call, event, context));
    }

    public static LogBindings direct(MethodCallExpr call, MessageArguments context) {
        List<Expression> inputs = call.getArguments();
        boolean slf4j = Loggers.isSlf4j(call);
        int start = !inputs.isEmpty() && marker(inputs.getFirst()) ? 1 : 0;
        Expression message = inputs.size() > start ? inputs.get(start) : null;
        List<Expression> args = new ArrayList<>();
        boolean unknown = context.collect(inputs, start + 1, args);
        // Перегрузка Logger.error(String, Throwable) принимает причину даже при явном null.
        boolean dedicated = slf4j && args.size() == 1 && start + 2 == inputs.size()
                && LogThrowable.dedicated(inputs.getLast());
        Expression cause = dedicated ? args.removeLast() : cause(args);
        return new LogBindings(message, args, List.of(), cause, slf4j, unknown, Loggers.isEnabledLevel(call));
    }

    public static LogBindings fluent(MethodCallExpr call, LogEvent event, MessageArguments context) {
        if (!event.variants().isEmpty()) {
            List<LogBindings> alternatives = event.variants().stream().map(steps ->
                    fluent(call, new LogEvent(event.enabled(), steps, event.uncertain()), context)).toList();
            List<Field> visible = new ArrayList<>();
            for (LogBindings branch : alternatives) {
                visible.addAll(branch.rendered(context.template(branch.message()).orElse(null)));
            }
            return new LogBindings(null, List.of(), visible, null, true, true, event.enabled(), alternatives);
        }
        List<Field> fields = new ArrayList<>();
        List<Expression> args = new ArrayList<>();
        Expression message = null;
        Expression cause = null;
        for (LogEvent.Step step : event.steps()) {
            List<Expression> values = step.arguments();
            if (values.isEmpty()) {
                continue;
            }
            switch (step.kind()) {
                case "addKeyValue" -> {
                    if (values.size() == 2) {
                        Expression key = values.getFirst();
                        Optional<String> label = context.template(key);
                        if (label.isEmpty()) {
                            fields.add(new Field("", key));
                        }
                        if (!LogEvent.unevaluated(values.getLast())) {
                            fields.add(new Field(label.orElse(""), values.getLast()));
                        }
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
            message = call.getArguments().size() == 1 ? LogEvent.supplied(call.getArgument(0)) : call.getArgument(0);
        }
        boolean unknown = context.collect(call.getArguments(), 1, args);
        if (cause == null || LogThrowable.role(cause) == LogThrowable.Role.NULL) {
            cause = cause(args);
        }
        return new LogBindings(message, args, fields, cause, true, unknown || event.uncertain(), event.enabled());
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
        if (LogThrowable.runtime(last)) {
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
            if (!LogEvent.unevaluated(argument)) {
                result.add(new Field(label, argument));
            }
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
