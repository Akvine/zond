package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;
import java.util.function.Predicate;

/** Отделяет Throwable в событии логгера от объекта, форматируемого обычным заполнителем. */
public final class ExceptionLog {
    private static final Set<String> ACTIVE = Set.of("atInfo", "atWarn", "atError");
    private static final Set<String> LEVELS = Set.of("INFO", "WARN", "ERROR");
    private static final int MAX_STEPS = 64;

    private ExceptionLog() {
    }

    public static boolean enabled(MethodCallExpr method) {
        if (Loggers.isEnabledLevel(method)) {
            return Loggers.isLogCall(method);
        }
        if (!method.getNameAsString().equals("log")) {
            return false;
        }
        Expression current = method.getScope().orElse(null);
        for (int i = 0; i < MAX_STEPS && current instanceof MethodCallExpr call; i++) {
            if (ACTIVE.contains(call.getNameAsString())) {
                return call.getScope().filter(Loggers::isLogger).isPresent();
            }
            if (call.getNameAsString().equals("atLevel") && call.getArguments().size() == 1) {
                Expression level = Nodes.unwrap(call.getArgument(0));
                String name = level.isFieldAccessExpr() ? level.asFieldAccessExpr().getNameAsString()
                        : level.isNameExpr() ? level.asNameExpr().getNameAsString() : "";
                return LEVELS.contains(name) && call.getScope().filter(Loggers::isLogger).isPresent();
            }
            current = call.getScope().orElse(null);
        }
        return false;
    }

    public static boolean preserves(LogBindings log, Predicate<Expression> tracked) {
        if (log.cause() != null) {
            return tracked.test(log.cause());
        }
        // Даже при стёртом статическом типе последнего аргумента SLF4J проверит Throwable во время исполнения.
        return !log.spreadUnknown() && !log.arguments().isEmpty() && tracked.test(log.arguments().getLast());
    }

    public static boolean frames(Expression step, Predicate<Expression> tracked) {
        if (!(Nodes.unwrap(step) instanceof MethodCallExpr call) || !enabled(call)) {
            return false;
        }
        LogBindings log = LogBindings.of(call).orElse(null);
        if (log == null) {
            return false;
        }
        for (LogBindings.Field field : log.rendered()) {
            if (Nodes.unwrap(field.value()) instanceof MethodCallExpr stack
                    && stack.getNameAsString().equals("getStackTrace") && stack.getArguments().isEmpty()
                    && stack.getScope().filter(tracked).isPresent()) {
                return true;
            }
        }
        return false;
    }
}
