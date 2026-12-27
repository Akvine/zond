package ru.akvine.zond.rules.support.time;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ValueOrigins;
import ru.akvine.zond.rules.support.metrics.MetricTypes;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Размерность известна из контракта API. Имена переменных и порядок величины числа доказательством не служат. */
public final class TimeAmounts {
    private static final Map<String, TimeUnit> TARGETS = Map.ofEntries(
            Map.entry("ofEpochMilli", TimeUnit.MILLISECONDS), Map.entry("ofEpochSecond", TimeUnit.SECONDS),
            Map.entry("ofDays", TimeUnit.DAYS), Map.entry("ofHours", TimeUnit.HOURS),
            Map.entry("ofMinutes", TimeUnit.MINUTES), Map.entry("ofSeconds", TimeUnit.SECONDS),
            Map.entry("ofMillis", TimeUnit.MILLISECONDS), Map.entry("ofNanos", TimeUnit.NANOSECONDS),
            Map.entry("plusMillis", TimeUnit.MILLISECONDS), Map.entry("minusMillis", TimeUnit.MILLISECONDS),
            Map.entry("plusSeconds", TimeUnit.SECONDS), Map.entry("minusSeconds", TimeUnit.SECONDS),
            Map.entry("plusNanos", TimeUnit.NANOSECONDS), Map.entry("minusNanos", TimeUnit.NANOSECONDS),
            Map.entry("plusMinutes", TimeUnit.MINUTES), Map.entry("minusMinutes", TimeUnit.MINUTES),
            Map.entry("plusHours", TimeUnit.HOURS), Map.entry("minusHours", TimeUnit.HOURS),
            Map.entry("plusDays", TimeUnit.DAYS), Map.entry("minusDays", TimeUnit.DAYS));
    private static final Set<String> EPOCH = Set.of("Instant", "ZonedDateTime", "OffsetDateTime", "LocalDateTime");
    private static final Set<String> EXTRA = Set.of("of", "plus", "minus", "sleep", "await", "get", "schedule", "record",
            "orTimeout", "completeOnTimeout", "scheduleWithFixedDelay", "scheduleAtFixedRate", "awaitTermination");
    private static final Set<String> AWAITABLE = Set.of("ExecutorService", "ThreadPoolExecutor", "ScheduledExecutorService",
            "ScheduledThreadPoolExecutor", "CountDownLatch", "Future", "CompletableFuture", "ScheduledFuture",
            "CyclicBarrier", "ForkJoinPool");

    private TimeAmounts() {
    }

    public static void inspect(Review scan) {
        scan.calls(TARGETS.keySet().toArray(String[]::new)).filter(call -> !call.getArguments().isEmpty())
                .forEach(call -> {
                    TimeUnit target = target(call);
                    if (target != null) {
                        verify(scan, call, 0, target);
                        if (call.getArguments().size() == 2 && Evidence.named(call, "ofSeconds", "ofEpochSecond")) {
                            verify(scan, call, 1, TimeUnit.NANOSECONDS);
                        }
                    }
                });
        scan.calls(EXTRA.toArray(String[]::new)).filter(call -> !call.getArguments().isEmpty())
                .forEach(call -> explicit(scan, call));
    }

    private static void explicit(Review scan, MethodCallExpr call) {
        int count = call.getArguments().size();
        if (count == 1 && Evidence.named(call, "sleep") && TemporalTypes.on(call, "java.lang.Thread")) {
            verify(scan, call, 0, TimeUnit.MILLISECONDS);
            return;
        }
        if (count < 2 || Evidence.named(call, "of") && !Evidence.receiver(call).endsWith("Duration")) {
            return;
        }
        TimeUnit unit = unit(call.getArgument(count - 1));
        if (unit == null) {
            return;
        }
        if (count == 2 && Evidence.named(call, "plus", "minus", "of")) {
            if (TemporalTypes.on(call, "java.time.Duration")
                    || call.getScope().filter(scope -> !TemporalTypes.timeType(scope).isEmpty()).isPresent()) {
                verify(scan, call, 0, unit);
            }
            return;
        }
        if (count == 2 && Evidence.named(call, "record")) {
            if (MetricTypes.receiver(call, "Timer")) {
                verify(scan, call, 0, unit);
            }
            return;
        }
        String type = Evidence.receiverType(call);
        if (!AWAITABLE.contains(type) || call.getScope().filter(scope ->
                LibraryTypes.compatible(scope, type, "java.util.concurrent." + type)).isEmpty()) {
            return;
        }
        verify(scan, call, count - 2, unit);
        if (count == 4 && Evidence.named(call, "scheduleWithFixedDelay", "scheduleAtFixedRate")) {
            verify(scan, call, 1, unit);
        }
    }

    private static TimeUnit target(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (name.startsWith("of")) {
            String type = name.startsWith("ofEpoch") ? "Instant" : "Duration";
            return TemporalTypes.on(call, "java.time." + type) ? TARGETS.get(name) : null;
        }
        return call.getScope().filter(scope -> !TemporalTypes.timeType(scope).isEmpty())
                .map(scope -> TARGETS.get(name)).orElse(null);
    }

    private static void verify(Review scan, MethodCallExpr call, int index, TimeUnit target) {
        Expression argument = call.getArgument(index);
        TimeUnit actual = source(argument, 0);
        if (actual != null && target != actual && TemporalTypes.active(call)) {
            scan.report(argument, "Аргумент " + (index + 1) + " для " + call.getNameAsString()
                    + " имеет размерность " + actual + ", ожидается " + target
                    + ". Преобразуйте единицы явно перед передачей значения");
        }
    }

    public static TimeUnit source(Expression argument, int depth) {
        if (depth >= 6) {
            return null;
        }
        Expression value = LocalTypes.initialExpression(argument);
        if (value.isCastExpr()) {
            return source(value.asCastExpr().getExpression(), depth + 1);
        }
        if (value instanceof BinaryExpr term) {
            return adjusted(term, depth);
        }
        if (!(value instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return null;
        }
        Expression receiver = call.getScope().orElseThrow();
        String name = call.getNameAsString();
        if (!call.getArguments().isEmpty() && unit(receiver) != null) {
            return switch (name) {
                case "toDays" -> TimeUnit.DAYS;
                case "toHours" -> TimeUnit.HOURS;
                case "toMinutes" -> TimeUnit.MINUTES;
                case "toSeconds" -> TimeUnit.SECONDS;
                case "toMillis" -> TimeUnit.MILLISECONDS;
                case "toMicros" -> TimeUnit.MICROSECONDS;
                case "toNanos" -> TimeUnit.NANOSECONDS;
                case "convert" -> unit(receiver);
                default -> null;
            };
        }
        if (Evidence.named(call, "currentTimeMillis", "nanoTime") && TemporalTypes.on(call, "java.lang.System")) {
            return name.equals("nanoTime") ? TimeUnit.NANOSECONDS : TimeUnit.MILLISECONDS;
        }
        if (name.equals("getMicroSeconds") && TemporalTypes.is(receiver, "org.postgresql.util.PGInterval")) {
            return TimeUnit.MICROSECONDS;
        }
        if (name.equals("getTime") && (TemporalTypes.is(receiver, "java.util.Date")
                || TemporalTypes.is(receiver, "java.sql.Timestamp"))) {
            return TimeUnit.MILLISECONDS;
        }
        String type = TemporalTypes.timeType(receiver);
        if (EPOCH.contains(type) && Evidence.named(call, "getEpochSecond", "toEpochSecond")) {
            return TimeUnit.SECONDS;
        }
        if ("Instant".equals(type) && name.equals("toEpochMilli")) {
            return TimeUnit.MILLISECONDS;
        }
        if (name.equals("getNano") && !type.isEmpty()) {
            return TimeUnit.NANOSECONDS;
        }
        if (!"Duration".equals(type)) {
            return null;
        }
        return switch (name) {
            case "toDays", "toDaysPart" -> TimeUnit.DAYS;
            case "toHours", "toHoursPart" -> TimeUnit.HOURS;
            case "toMinutes", "toMinutesPart" -> TimeUnit.MINUTES;
            case "getSeconds", "toSeconds", "toSecondsPart" -> TimeUnit.SECONDS;
            case "toMillis", "toMillisPart" -> TimeUnit.MILLISECONDS;
            case "toNanos", "toNanosPart" -> TimeUnit.NANOSECONDS;
            default -> null;
        };
    }

    private static TimeUnit unit(Expression expression) {
        String code = TemporalTypes.constantName(expression);
        if (code.isEmpty() || !TemporalTypes.constantOwner(expression, "java.util.concurrent.TimeUnit")
                && TemporalTypes.chrono(expression) == null) {
            return null;
        }
        return switch (code) {
            case "DAYS" -> TimeUnit.DAYS;
            case "HOURS" -> TimeUnit.HOURS;
            case "MINUTES" -> TimeUnit.MINUTES;
            case "SECONDS" -> TimeUnit.SECONDS;
            case "MILLIS", "MILLISECONDS" -> TimeUnit.MILLISECONDS;
            case "MICROS", "MICROSECONDS" -> TimeUnit.MICROSECONDS;
            case "NANOS", "NANOSECONDS" -> TimeUnit.NANOSECONDS;
            default -> null;
        };
    }

    private static TimeUnit adjusted(BinaryExpr term, int depth) {
        BinaryExpr.Operator operator = term.getOperator();
        if (operator == BinaryExpr.Operator.MINUS || operator == BinaryExpr.Operator.PLUS) {
            TimeUnit left = source(term.getLeft(), depth + 1);
            TimeUnit right = source(term.getRight(), depth + 1);
            if (left != null && (right == left || ValueOrigins.number(term.getRight()) != Long.MIN_VALUE)) {
                return left;
            }
            return operator == BinaryExpr.Operator.PLUS && ValueOrigins.number(term.getLeft()) != Long.MIN_VALUE
                    ? right : null;
        }
        if (operator != BinaryExpr.Operator.DIVIDE && operator != BinaryExpr.Operator.MULTIPLY) {
            return null;
        }
        long factor = ValueOrigins.number(term.getRight());
        Expression amount = term.getLeft();
        if (factor == Long.MIN_VALUE && operator == BinaryExpr.Operator.MULTIPLY) {
            factor = ValueOrigins.number(term.getLeft());
            amount = term.getRight();
        }
        TimeUnit measured = source(amount, depth + 1);
        if (measured == null || factor < 1) {
            return null;
        }
        for (TimeUnit candidate : TimeUnit.values()) {
            long conversion = operator == BinaryExpr.Operator.MULTIPLY
                    ? candidate.convert(1, measured) : measured.convert(1, candidate);
            if (conversion == factor) {
                return candidate;
            }
        }
        return null;
    }
}
