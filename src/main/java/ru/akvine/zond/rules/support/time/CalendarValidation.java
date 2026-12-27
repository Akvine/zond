package ru.akvine.zond.rules.support.time;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.Set;

public final class CalendarValidation {
    private static final Set<String> CALENDAR = Set.of("LocalDate", "LocalDateTime", "OffsetDateTime",
            "ZonedDateTime", "Year", "YearMonth");

    private CalendarValidation() {
    }

    public static void normalization(Review scan) {
        scan.calls("parse").filter(CalendarValidation::parsesCalendar)
                .filter(parse -> acceptsOnSuccess(parse, parse.getArgument(1)))
                .filter(parse -> CalendarFormat.alternatives(parse.getArgument(1)).stream()
                        .anyMatch(CalendarFormat::normalizesDay))
                .forEach(parse -> scan.report(parse, "Форматтер в режиме SMART или LENIENT может принять "
                        + "несуществующую дату, например 31 апреля. Валидируйте с uuuu и ResolverStyle.STRICT"));
    }

    public static void strictYear(Review scan) {
        scan.calls("parse").filter(CalendarValidation::parsesCalendar)
                .filter(parse -> CalendarFormat.alternatives(parse.getArgument(1)).stream()
                        .anyMatch(CalendarFormat::strictYearWithoutEra))
                .forEach(parse -> scan.report(parse, "При ResolverStyle.STRICT год эры y без поля G не задаёт "
                        + "календарный год. Для обычной даты используйте uuuu вместо yyyy"));
    }

    private static boolean parsesCalendar(MethodCallExpr parse) {
        if (parse.getArguments().size() != 2 || parse.getScope().isEmpty()) {
            return false;
        }
        String owner = Evidence.receiver(parse);
        String name = owner.startsWith("java.time.") ? owner.substring("java.time.".length()) : owner;
        return CALENDAR.contains(name) && TemporalTypes.on(parse, "java.time." + name) && TemporalTypes.active(parse);
    }

    private static boolean acceptsOnSuccess(MethodCallExpr parse, Expression formatter) {
        MethodDeclaration owner = Evidence.method(parse).orElse(null);
        BlockStmt block = parse.findAncestor(BlockStmt.class).orElse(null);
        if (owner == null || block == null || !Evidence.discarded(parse)) {
            return false;
        }
        ValueOrigins values = new ValueOrigins(owner);
        for (ReturnStmt exit : owner.findAll(ReturnStmt.class)) {
            if (!Evidence.before(parse, exit) || Nodes.isInNestedScope(exit, owner)
                    || Branches.guardedBeforeOnNormalPath(exit, parse)
                    || ConstantValues.isUnreachable(exit, owner) || exit.getExpression().isEmpty()) {
                continue;
            }
            Expression value = exit.getExpression().orElseThrow();
            if (!(ConstantValues.condition(value).orElse(false) || values.same(value, formatter))) {
                continue;
            }
            // Между разбором и ответом может выполняться независимая проверка календаря.
            if (block.getStatements().stream().noneMatch(step -> Evidence.between(parse, step, exit))) {
                return true;
            }
        }
        return false;
    }

    public static void legacy(Review scan) {
        scan.calls("parse").filter(call -> call.getArguments().size() == 1 && call.getScope().isPresent())
                .filter(call -> TemporalTypes.active(call) && acceptsOnSuccess(call, call.getScope().orElseThrow()))
                .forEach(call -> Evidence.method(call).ifPresent(owner -> legacy(call, owner, scan)));
    }

    private static void legacy(MethodCallExpr parse, MethodDeclaration owner, Review scan) {
        ValueOrigins values = new ValueOrigins(owner);
        Expression formatter = parse.getScope().orElseThrow();
        Expression initial = values.source(formatter);
        if (!(initial instanceof ObjectCreationExpr creation)
                || !TemporalTypes.is(creation, "java.text.SimpleDateFormat")) {
            return;
        }
        boolean lenient = true;
        for (MethodCallExpr call : owner.findAll(MethodCallExpr.class)) {
            if (!Evidence.before(call, parse) || Nodes.isInNestedScope(call, owner)
                    || ConstantValues.isUnreachable(call, owner)) {
                continue;
            }
            if (call.getArguments().stream().anyMatch(arg -> values.same(arg, formatter))) {
                lenient = false;
                continue;
            }
            Expression scope = call.getScope().orElse(null);
            if (scope == null) {
                continue;
            }
            if (scope instanceof MethodCallExpr getter && Evidence.named(getter, "getCalendar")
                    && getter.getScope().isPresent() && Evidence.named(call, "setLenient")) {
                scope = getter.getScope().orElseThrow();
            }
            if (!values.same(scope, formatter)) {
                continue;
            }
            if (Evidence.named(call, "setCalendar")) {
                return;
            }
            if (Evidence.named(call, "setLenient") && call.getArguments().size() == 1) {
                lenient = !Branches.guardedBeforeOnNormalPath(call, parse)
                        && ConstantValues.condition(call.getArgument(0)).orElse(false);
            }
        }
        if (lenient) {
            scan.report(parse, "SimpleDateFormat по умолчанию переносит лишние дни на следующий месяц. "
                    + "Вызовите setLenient(false) и проверяйте потребление всей строки либо используйте "
                    + "строгий DateTimeFormatter");
        }
    }
}
