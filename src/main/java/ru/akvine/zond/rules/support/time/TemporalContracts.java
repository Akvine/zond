package ru.akvine.zond.rules.support.time;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.MonthDay;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Period;
import java.time.Year;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.Temporal;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** Проверяются только известные вызовы JDK. Код и форматтеры сканируемого приложения не исполняются. */
public final class TemporalContracts {
    private static final Set<String> INVALID = Set.of("DateTimeException", "DateTimeParseException",
            "RuntimeException", "Exception", "Throwable");
    private static final Set<String> UNSUPPORTED = Set.of("UnsupportedTemporalTypeException", "DateTimeException",
            "RuntimeException", "Exception", "Throwable");
    private static final Map<String, Function<String, Object>> ISO = Map.ofEntries(
            Map.entry("Instant", Instant::parse), Map.entry("LocalDate", LocalDate::parse),
            Map.entry("LocalTime", LocalTime::parse), Map.entry("LocalDateTime", LocalDateTime::parse),
            Map.entry("Duration", Duration::parse), Map.entry("Period", Period::parse),
            Map.entry("OffsetDateTime", OffsetDateTime::parse), Map.entry("OffsetTime", OffsetTime::parse),
            Map.entry("Year", Year::parse), Map.entry("YearMonth", YearMonth::parse),
            Map.entry("MonthDay", MonthDay::parse), Map.entry("ZonedDateTime", ZonedDateTime::parse));
    private static final Map<String, Temporal> REPRESENTATIVES = Map.of(
            "Instant", Instant.EPOCH, "LocalDate", LocalDate.EPOCH, "LocalTime", LocalTime.NOON,
            "LocalDateTime", LocalDate.EPOCH.atStartOfDay(), "OffsetTime", LocalTime.NOON.atOffset(ZoneOffset.UTC),
            "OffsetDateTime", Instant.EPOCH.atOffset(ZoneOffset.UTC), "ZonedDateTime", Instant.EPOCH.atZone(ZoneOffset.UTC),
            "Year", Year.of(2000), "YearMonth", YearMonth.of(2000, 1));
    private static final Set<String> NO_SECONDS = Set.of("LocalDate", "Year", "YearMonth");

    private TemporalContracts() {
    }

    public static void literal(Review scan) {
        scan.calls("parse").filter(parse -> parse.getArguments().size() == 1 || parse.getArguments().size() == 2).forEach(parse -> {
            String type = TemporalTypes.factoryType(parse);
            if (!ISO.containsKey(type) || !TemporalTypes.active(parse) || CodeContexts.isCaught(parse, INVALID)) {
                return;
            }
            Object value = ConstantValues.evaluate(parse.getArgument(0)).orElse(null);
            if (!(value instanceof String text) || text.length() > 256) {
                return;
            }
            if (parse.getArguments().size() == 1 && !validIso(type, text)) {
                scan.report(parse, "Константа не разбирается вызовом " + type
                        + ".parse без форматтера. Проверьте календарную дату, смещение и обозначения ISO-8601");
            } else if (parse.getArguments().size() == 2
                    && formatted(type, text, parse.getArgument(1)).filter(valid -> !valid).isPresent()) {
                scan.report(parse, "Константа не разбирается вызовом " + type
                        + ".parse с указанным DateTimeFormatter. Проверьте поля даты и времени, формат и режим разбора");
            }
        });
    }

    public static Optional<Boolean> formatted(String type, String text, Expression format) {
        if (type.isEmpty() || text == null || text.length() > 256) {
            return Optional.empty();
        }
        DateTimeFormatter formatter = KnownDateFormats.resolve(format);
        if (formatter == null) {
            return Optional.empty();
        }
        try {
            switch (type) {
                case "LocalDate" -> LocalDate.parse(text, formatter);
                case "LocalTime" -> LocalTime.parse(text, formatter);
                case "LocalDateTime" -> LocalDateTime.parse(text, formatter);
                case "OffsetTime" -> OffsetTime.parse(text, formatter);
                case "OffsetDateTime" -> OffsetDateTime.parse(text, formatter);
                case "ZonedDateTime" -> ZonedDateTime.parse(text, formatter);
                case "Year" -> Year.parse(text, formatter);
                case "YearMonth" -> YearMonth.parse(text, formatter);
                case "MonthDay" -> MonthDay.parse(text, formatter);
                default -> {
                    return Optional.empty();
                }
            }
            return Optional.of(true);
        } catch (DateTimeException | ArithmeticException | NumberFormatException invalid) {
            return Optional.of(false);
        }
    }

    public static boolean validIso(String type, String text) {
        Function<String, Object> parser = ISO.get(type);
        if (parser == null || text == null || text.length() > 256) {
            return false;
        }
        try {
            parser.apply(text);
            return true;
        } catch (DateTimeException | ArithmeticException | NumberFormatException invalid) {
            return false;
        }
    }

    public static ChronoUnit unsupportedInstant(MethodCallExpr call) {
        int position = Evidence.named(call, "truncatedTo") ? 0 : 1;
        if (call.getArguments().size() != position + 1 || call.getScope().isEmpty()) {
            return null;
        }
        ChronoUnit unit = TemporalTypes.chrono(call.getArgument(position));
        return unit != null && !Instant.EPOCH.isSupported(unit)
                && "Instant".equals(TemporalTypes.timeType(call.getScope().orElseThrow()))
                && TemporalTypes.active(call) && !CodeContexts.isCaught(call, UNSUPPORTED) ? unit : null;
    }

    public static void unsupported(Review scan) {
        scan.calls("of", "plus", "minus", "between", "until").forEach(call -> {
            String method = call.getNameAsString();
            if ((method.equals("of") || method.equals("between")) && !TemporalTypes.on(call, "java.time.Duration")) {
                return;
            }
            String problem = problem(call);
            if (problem != null && TemporalTypes.active(call) && !CodeContexts.isCaught(call, UNSUPPORTED)) {
                scan.report(call, problem);
            }
        });
    }

    private static String problem(MethodCallExpr call) {
        int count = call.getArguments().size();
        if (count == 2 && Evidence.named(call, "between")) {
            String start = TemporalTypes.timeType(call.getArgument(0));
            String end = TemporalTypes.timeType(call.getArgument(1));
            if (NO_SECONDS.contains(start) || NO_SECONDS.contains(end) && REPRESENTATIVES.containsKey(start)) {
                return "Duration.between нельзя вычислить с точностью до секунд для календарной даты без времени. "
                        + "Для календарного интервала используйте Period или ChronoUnit.DAYS";
            }
            return null;
        }
        if (count == 2) {
            ChronoUnit unit = TemporalTypes.chrono(call.getArgument(1));
            if (unit == null) {
                return null;
            }
            String type = Evidence.named(call, "of") ? "Duration" : call.getScope().map(TemporalTypes::timeType).orElse("");
            if (type.equals("Instant")) {
                // На арифметику Instant уже указывает специализированное правило jr:184.
                return null;
            }
            if (type.equals("Duration")) {
                if (unit.isDurationEstimated() && unit != ChronoUnit.DAYS) {
                    return "Duration не поддерживает единицу " + unit + " переменной длины. "
                            + "Примените календарную операцию к дате";
                }
            } else if (REPRESENTATIVES.containsKey(type) && !REPRESENTATIVES.get(type).isSupported(unit)) {
                return type + " не поддерживает единицу " + unit + " в " + call.getNameAsString()
                        + "(). Выберите соответствующий тип даты или времени";
            }
        } else if (count == 1 && Evidence.named(call, "plus", "minus") && call.getScope().isPresent()
                && NO_SECONDS.contains(TemporalTypes.timeType(call.getScope().orElseThrow()))) {
            Duration amount = duration(call.getArgument(0));
            if (amount != null && !amount.isZero()) {
                return "Календарная дата без времени не поддерживает прибавление и вычитание ненулевого Duration. "
                        + "Проверьте, нужен ли Period";
            }
        }
        return null;
    }

    public static Duration duration(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (TemporalTypes.constantName(value).equals("ZERO") && TemporalTypes.constantOwner(value, "java.time.Duration")) {
            return Duration.ZERO;
        }
        if (!(value instanceof MethodCallExpr call) || call.getArguments().size() != 1
                || !TemporalTypes.on(call, "java.time.Duration")) {
            return null;
        }
        long units = ValueOrigins.number(call.getArgument(0));
        if (units == Long.MIN_VALUE) {
            return null;
        }
        try {
            return switch (call.getNameAsString()) {
                case "ofDays" -> Duration.ofDays(units);
                case "ofHours" -> Duration.ofHours(units);
                case "ofMinutes" -> Duration.ofMinutes(units);
                case "ofSeconds" -> Duration.ofSeconds(units);
                case "ofMillis" -> Duration.ofMillis(units);
                case "ofNanos" -> Duration.ofNanos(units);
                default -> null;
            };
        } catch (ArithmeticException tooLarge) {
            return null;
        }
    }

    public static void gap(Review scan) {
        scan.calls("atZone").filter(call -> call.getScope().isPresent() && call.getArguments().size() == 1)
                .filter(TemporalTypes::active).forEach(call -> {
                    Expression zone = LocalTypes.initialExpression(call.getArgument(0));
                    if (!(zone instanceof MethodCallExpr factory) || !Evidence.named(factory, "of")
                            || factory.getArguments().size() != 1 || !TemporalTypes.on(factory, "java.time.ZoneId")) {
                        return;
                    }
                    String id = TemporalTypes.literal(factory.getArgument(0));
                    if (id.isEmpty()) {
                        return;
                    }
                    try {
                        LocalDateTime time = localTime(call.getScope().orElseThrow());
                        if (time != null && ZoneId.of(id).getRules().getValidOffsets(time).isEmpty()) {
                            scan.report(call, "Локальное время попадает в пропуск при переводе часов. "
                                    + "По правилам часовых поясов JDK вызов atZone изменит локальное время");
                        }
                    } catch (DateTimeException unknown) {
                        // Неверную дату или отсутствующую в локальной базе зону нельзя считать переводом часов.
                    }
                });
    }

    private static LocalDateTime localTime(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (!(value instanceof MethodCallExpr call) || !TemporalTypes.on(call, "java.time.LocalDateTime")) {
            return null;
        }
        int count = call.getArguments().size();
        if (count == 1 && Evidence.named(call, "parse")) {
            return LocalDateTime.parse(TemporalTypes.literal(call.getArgument(0)));
        }
        if (Evidence.named(call, "of") && count >= 5 && count <= 7) {
            int[] parts = new int[7];
            for (int i = 0; i < count; i++) {
                long part = ValueOrigins.number(call.getArgument(i));
                if (part < Integer.MIN_VALUE || part > Integer.MAX_VALUE) {
                    return null;
                }
                parts[i] = (int) part;
            }
            return LocalDateTime.of(parts[0], parts[1], parts[2], parts[3], parts[4], parts[5], parts[6]);
        }
        return null;
    }
}
