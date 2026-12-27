package ru.akvine.zond.rules.support.identifiers;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Review;

/** Различает метку UUIDv1 в 100-наносекундных интервалах и 48 бит миллисекунд Unix в UUIDv7. */
public final class UuidTime {
    private static final long MAX_EPOCH = (1L << 48) - 1;

    private UuidTime() {
    }

    public static void epoch(Review scan, MethodCallExpr call, boolean range) {
        if (call.getArguments().size() != 1 || !JavaApiTypes.staticOwner(call, UuidSources.JDK)) {
            return;
        }
        Expression argument = call.getArgument(0);
        if (range) {
            Long millis = UuidSources.integer(argument);
            if (millis != null && (millis < 0 || millis > MAX_EPOCH)
                    && !UuidBranches.caught(call, "IllegalArgumentException")) {
                scan.reportAt(call.getName(), "Java UUID.ofEpochMillis принимает значения от 0 до " + MAX_EPOCH
                        + ". Для этого аргумента метод выбросит IllegalArgumentException.");
            }
        } else if (UuidSources.dereference(argument) instanceof MethodCallExpr value) {
            if (seconds(value) || value.getNameAsString().equals("nanoTime")
                    && JavaApiTypes.staticOwner(value, "java.lang.System")) {
                scan.reportAt(call.getName(), "UUIDv7 ожидает миллисекунды с начала 1970 года UTC. "
                        + "Проверьте источник времени и единицы, например Instant.toEpochMilli().");
            }
        }
    }

    private static boolean seconds(MethodCallExpr value) {
        if (!value.getNameAsString().equals("getEpochSecond") || value.getScope().isEmpty()) {
            return false;
        }
        Expression instant = UuidSources.dereference(value.getScope().get());
        return LibraryTypes.isType(instant, "java.time.Instant") || instant instanceof MethodCallExpr create
                && JavaApiTypes.staticOwner(create, "java.time.Instant");
    }

    public static void conversion(Review scan, MethodCallExpr target) {
        if (target.getArguments().size() != 1 || !JavaApiTypes.staticOwner(target, "java.time.Instant")) {
            return;
        }
        boolean seconds = target.getNameAsString().equals("ofEpochSecond");
        Expression argument = UuidSources.dereference(target.getArgument(0));
        boolean shifted = false;
        if (argument instanceof BinaryExpr shift && (shift.getOperator() == BinaryExpr.Operator.SIGNED_RIGHT_SHIFT
                || shift.getOperator() == BinaryExpr.Operator.UNSIGNED_RIGHT_SHIFT)
                && Long.valueOf(16L).equals(UuidSources.integer(shift.getRight()))) {
            shifted = true;
            argument = UuidSources.dereference(shift.getLeft());
        }
        if (!(argument instanceof MethodCallExpr source) || source.getScope().isEmpty()
                || !source.getArguments().isEmpty()) {
            return;
        }
        String method = source.getNameAsString();
        if (!method.equals("timestamp") && !method.equals("getMostSignificantBits")
                && !method.equals("getLeastSignificantBits")) {
            return;
        }
        UuidOrigin id = UuidSources.resolve(source.getScope().get());
        if (method.equals("timestamp")) {
            if (id.identifier() && (id.version() == 1 || id.version() < 0
                    && !UuidBranches.proven(source, source.getScope().get(), false))) {
                scan.reportAt(target.getName(), "UUID.timestamp() измеряется в интервалах по 100 нс с 15 октября 1582 года. "
                        + "Сначала переведите точку отсчёта и единицы к Unix-времени.");
            }
        } else if (id.version() == 7 && (seconds || !shifted || method.equals("getLeastSignificantBits"))) {
            scan.reportAt(target.getName(), "Метка UUIDv7 занимает 48 старших бит. Для UTC используйте "
                    + "Instant.ofEpochMilli(id.getMostSignificantBits() >>> 16).");
        }
    }
}
