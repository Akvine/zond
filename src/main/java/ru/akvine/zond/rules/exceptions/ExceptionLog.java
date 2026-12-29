package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.LogEvent;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.MessageArguments;
import ru.akvine.zond.rules.support.Nodes;

import java.util.function.Predicate;

/** Отделяет Throwable в событии логгера от объекта, форматируемого обычным заполнителем. */
public final class ExceptionLog {
    private ExceptionLog() {
    }

    public static boolean enabled(MethodCallExpr method) {
        if (Loggers.isEnabledLevel(method)) {
            return Loggers.isLogCall(method);
        }
        return LogEvent.of(method, MessageArguments.LOCAL).map(LogEvent::enabled).orElse(false);
    }

    /** Для дублирования достаточно одной записи. Сохранение причины требуется на каждом пути. */
    public static boolean records(LogBindings log, Predicate<Expression> tracked, boolean findDuplicate) {
        if (log.alternatives().isEmpty()) {
            return preserves(log, tracked);
        }
        if (findDuplicate) {
            return log.alternatives().stream().anyMatch(branch -> preserves(branch, tracked));
        }
        return log.alternatives().stream().allMatch(branch -> preserves(branch, tracked));
    }

    public static boolean preserves(LogBindings log, Predicate<Expression> tracked) {
        if (log.cause() != null) {
            return tracked.test(log.cause());
        }
        // Даже при стёртом статическом типе последнего аргумента SLF4J проверит Throwable во время исполнения.
        return !log.spreadUnknown() && !log.arguments().isEmpty() && tracked.test(log.arguments().getLast());
    }

    public static boolean frames(Expression step, Predicate<Expression> tracked) {
        if (!(Nodes.unwrap(step) instanceof MethodCallExpr call)) {
            return false;
        }
        LogBindings log = LogBindings.of(call).orElse(null);
        if (log == null || !log.enabled()) {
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
