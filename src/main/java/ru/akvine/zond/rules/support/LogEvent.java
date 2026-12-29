package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Операции над одним событием SLF4J в порядке их фактического выполнения. */
public record LogEvent(boolean enabled, List<Step> steps, boolean uncertain, List<List<Step>> variants) {
    public LogEvent(boolean enabled, List<Step> steps, boolean uncertain) {
        this(enabled, steps, uncertain, List.of());
    }

    public static final String BUILDER = "org.slf4j.spi.LoggingEventBuilder";
    public static final int LIMIT = 64;
    public static final Set<String> LEVELS = Set.of("atTrace", "atDebug", "atInfo", "atWarn", "atError", "atLevel");
    public static final Set<String> STEPS = Set.of("addArgument", "addKeyValue", "addMarker", "setCause", "setMessage");
    private static final Set<String> ACTIVE = Set.of("atInfo", "atWarn", "atError");
    private static final Set<String> ACTIVE_LEVELS = Set.of("INFO", "WARN", "ERROR");

    public record Step(String kind, List<Expression> arguments) {
        public static Step of(MethodCallExpr method, CallFrame frame) {
            List<Expression> inputs = new ArrayList<>(method.getArguments().size());
            String kind = method.getNameAsString();
            for (Expression argument : method.getArguments()) {
                Expression value = capture(argument, frame);
                if (kind.equals("addArgument") || kind.equals("setMessage")
                        || kind.equals("addKeyValue") && !inputs.isEmpty()) {
                    if (!kind.equals("addKeyValue") || suppliesObject(argument)) {
                        value = supplied(value);
                    }
                }
                inputs.add(value);
            }
            return new Step(kind, inputs);
        }
    }

    /** Для обычной цепочки вызовов не требуется обход метода или граф определений. */
    public static Optional<LogEvent> of(MethodCallExpr terminal, MessageArguments context) {
        if (!terminal.getNameAsString().equals("log") || terminal.getScope().isEmpty()) {
            return Optional.empty();
        }
        List<Step> steps = new ArrayList<>();
        Expression receiver = Nodes.unwrap(terminal.getScope().get());
        while (receiver instanceof MethodCallExpr call && steps.size() < LIMIT) {
            if (LEVELS.contains(call.getNameAsString())) {
                if (call.getScope().filter(Loggers::isLogger).isEmpty()) {
                    return Optional.empty();
                }
                Collections.reverse(steps);
                return Optional.of(new LogEvent(enabled(call, null), steps, false));
            }
            if (!STEPS.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
                break;
            }
            steps.add(Step.of(call, null));
            receiver = Nodes.unwrap(call.getScope().get());
        }
        return new LogEventTrace(terminal, context).read(receiver);
    }

    public static boolean enabled(MethodCallExpr start, CallFrame frame) {
        if (!start.getNameAsString().equals("atLevel") || start.getArguments().size() != 1) {
            return ACTIVE.contains(start.getNameAsString());
        }
        Expression level = LocalTypes.initialExpression(capture(start.getArgument(0), frame));
        String name = level.isFieldAccessExpr() ? level.asFieldAccessExpr().getNameAsString()
                : level.isNameExpr() ? level.asNameExpr().getNameAsString() : "";
        return ACTIVE_LEVELS.contains(name);
    }

    /** setCause и addArgument ещё не публикуют запись. Значение может быть заменено до log(). */
    public static boolean prepares(MethodCallExpr call) {
        if (STEPS.contains(call.getNameAsString())) {
            Expression receiver = call.getScope().orElse(null);
            for (int step = 0; receiver != null && step < LIMIT; step++) {
                Expression current = LocalTypes.initialExpression(receiver);
                if (!(current instanceof MethodCallExpr method)) {
                    break;
                }
                if (LEVELS.contains(method.getNameAsString())) {
                    return method.getScope().filter(Loggers::isLogger).isPresent();
                }
                if (!STEPS.contains(method.getNameAsString())) {
                    break;
                }
                receiver = method.getScope().orElse(null);
            }
            if (receiver != null && LibraryTypes.isType(receiver, BUILDER)) {
                return true;
            }
        }
        return call.getArguments().stream().anyMatch(input -> LibraryTypes.isType(input, BUILDER));
    }

    /** Вспомогательный метод получает значение параметра на момент вызова. */
    public static Expression capture(Expression input, CallFrame frame) {
        Expression current = Nodes.unwrap(input);
        for (int depth = 0; frame != null && depth < 8 && current.isNameExpr(); depth++) {
            Node declared = LocalTypes.findDeclaration(current).orElse(null);
            if (declared != null && ConstantValues.isReassigned(declared)) {
                Expression initial = frame.definitions().source(current);
                if (initial == current) {
                    break;
                }
                current = initial;
                continue;
            }
            if (frame.outer() == null) {
                break;
            }
            if (declared instanceof Parameter parameter && frame.argument(parameter) != null) {
                current = Nodes.unwrap(frame.argument(parameter));
                frame = frame.outer();
            } else {
                Expression initial = LocalTypes.initialExpression(current);
                if (initial == current) {
                    break;
                }
                current = initial;
            }
        }
        return current;
    }

    /** addKeyValue принимает Supplier<Object>, а addArgument допускает Supplier<?>. */
    public static boolean suppliesObject(Expression input) {
        Expression value = Nodes.unwrap(input);
        if (value.isLambdaExpr() || value.isMethodReferenceExpr()) {
            return true;
        }
        Type declared = value.isCastExpr() ? value.asCastExpr().getType() : LibraryTypes.declared(value).orElse(null);
        return declared != null && LibraryTypes.isType(declared, "java.util.function.Supplier")
                && LibraryTypes.argument(declared, 0).map(argument -> LocalTypes.typeName(argument).equals("Object"))
                .orElse(true);
    }

    /** Если выбрана перегрузка Object, форматируется объект функции, её код не вызывается. */
    public static boolean unevaluated(Expression input) {
        Expression value = Nodes.unwrap(input);
        if (!value.isCastExpr() && !value.isNameExpr()) {
            return false;
        }
        Expression source = LocalTypes.initialExpression(value);
        if (source.isCastExpr()) {
            source = LocalTypes.initialExpression(source.asCastExpr().getExpression());
        }
        return source.isLambdaExpr() || source.isMethodReferenceExpr();
    }

    /** Только перегрузки, принимающие Supplier, вычисляют его результат. */
    public static Expression supplied(Expression input) {
        Expression current = Nodes.unwrap(input);
        if (!current.isLambdaExpr() && !current.isMethodReferenceExpr()
                && !LibraryTypes.isType(current, "java.util.function.Supplier")) {
            return input;
        }
        Expression source = LocalTypes.initialExpression(current);
        if (source.isCastExpr()) {
            source = LocalTypes.initialExpression(source.asCastExpr().getExpression());
        }
        if (source instanceof LambdaExpr lambda && lambda.getParameters().isEmpty()) {
            if (lambda.getExpressionBody().isPresent()) {
                return Nodes.unwrap(lambda.getExpressionBody().get());
            }
            List<ReturnStmt> returns = lambda.getBody().findAll(ReturnStmt.class,
                    statement -> !Nodes.isInNestedScope(statement, lambda));
            if (returns.size() == 1) {
                return returns.getFirst().getExpression().orElse(input);
            }
        }
        return source.isMethodReferenceExpr() ? source : input;
    }
}
