package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Locale;
import java.util.Set;

/** Выделяет ограниченный возврат в очередь. Флаг multiple и флаг requeue у basicNack различаются. */
public final class RabbitRequeue {
    private static final Set<String> LIMITS = Set.of("attempt", "attempts", "retry", "retrycount", "retries",
            "deliverycount", "deliveryattempt", "redeliverycount", "xdeliverycount", "deathcount");
    private static final Set<String> REDELIVERY = Set.of("redelivered", "redeliver", "isredelivered", "isredeliver",
            "getredelivered", "amqpredelivered", "getredeliver");

    private RabbitRequeue() {
    }

    public static boolean requestsRequeue(MethodCallExpr response) {
        int position = switch (response.getNameAsString()) {
            case "basicReject" -> 1;
            case "basicNack" -> 2;
            default -> -1;
        };
        return position >= 0 && response.getArguments().size() == position + 1
                && ConstantValues.condition(response.getArgument(position)).orElse(false);
    }

    public static boolean limited(Node response) {
        return Guards.guardedByBranch(response, RabbitRequeue::provesLimit);
    }

    private static boolean provesLimit(Expression guard, boolean truth) {
        Expression check = Nodes.unwrap(guard);
        if (!truth && REDELIVERY.contains(key(check))) {
            return true;
        }
        if (!(check instanceof BinaryExpr comparison)) {
            return false;
        }
        Expression left = Nodes.unwrap(comparison.getLeft());
        Expression right = Nodes.unwrap(comparison.getRight());
        boolean counterOnLeft = LIMITS.contains(key(left));
        if (!counterOnLeft && !LIMITS.contains(key(right))) {
            return false;
        }
        return switch (comparison.getOperator()) {
            case LESS, LESS_EQUALS -> truth == counterOnLeft;
            case GREATER, GREATER_EQUALS -> truth != counterOnLeft;
            case EQUALS -> truth;
            case NOT_EQUALS -> !truth;
            default -> false;
        };
    }

    private static String key(Expression value) {
        String name;
        if (value.isNameExpr()) {
            name = value.asNameExpr().getNameAsString();
        } else if (value.isMethodCallExpr()) {
            name = value.asMethodCallExpr().getNameAsString();
        } else if (value.isFieldAccessExpr()) {
            name = value.asFieldAccessExpr().getNameAsString();
        } else {
            return "";
        }
        String normalized = name.replace("_", "").toLowerCase(Locale.ROOT);
        if (normalized.startsWith("get") && LIMITS.contains(normalized.substring(3))) {
            return normalized.substring(3);
        }
        return normalized;
    }
}
