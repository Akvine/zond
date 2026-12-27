package ru.akvine.zond.rules.support.time;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.ReachingDefinitions;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Компоненты времени имеют фиксированный разряд, знак и диапазон. */
public final class DurationParts {
    private static final Set<String> FRACTIONS = Set.of("toMillisPart", "getNano", "toNanosPart", "getMicroSeconds");
    private static final Set<String> PARTS = Set.of("toHoursPart", "toMinutesPart", "toSecondsPart");

    private DurationParts() {
    }

    public static void fractionalText(Review scan) {
        if (!ProjectWords.hasAny(scan.context().sources(), FRACTIONS)) {
            return;
        }
        scan.calls("parseDouble", "parseFloat", "valueOf").filter(call -> call.getArguments().size() == 1
                && (TemporalTypes.on(call, "java.lang.Double") || TemporalTypes.on(call, "java.lang.Float")))
                .forEach(call -> fraction(call, call.getArgument(0), scan));
        scan.context().sources().forEach(file -> file.nodesOf(ObjectCreationExpr.class).stream()
                .filter(call -> call.getArguments().size() == 1 && TemporalTypes.is(call, "java.math.BigDecimal"))
                .forEach(call -> fraction(call, call.getArgument(0), scan)));
    }

    private static void fraction(Node parse, Expression argument, Review scan) {
        Expression text = LocalTypes.initialExpression(argument);
        if (!(text instanceof BinaryExpr join) || join.getOperator() != BinaryExpr.Operator.PLUS
                || !endsAtPoint(join.getLeft()) || !(LocalTypes.initialExpression(join.getRight()) instanceof MethodCallExpr part)
                || !FRACTIONS.contains(part.getNameAsString()) || !TemporalTypes.active(parse)) {
            return;
        }
        TimeUnit unit = TimeAmounts.source(part, 0);
        if (unit == null) {
            return;
        }
        int digits = switch (unit) {
            case MILLISECONDS -> 3;
            case MICROSECONDS -> 6;
            case NANOSECONDS -> 9;
            default -> 0;
        };
        if (digits > 0) {
            scan.report(parse, "При добавлении " + part.getNameAsString()
                    + "() к тексту секунд пропадают ведущие нули. Используйте арифметическое преобразование "
                    + "или дополните дробную часть слева до " + digits + " знаков");
        }
    }

    private static boolean endsAtPoint(Expression expression) {
        Expression end = LocalTypes.initialExpression(expression);
        if (end instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            end = binary.getRight();
        }
        return TemporalTypes.literal(end).endsWith(".");
    }

    public static void total(Review scan) {
        scan.calls("toHoursPart", "toMinutesPart", "toSecondsPart", "toMillisPart")
                .filter(call -> call.getScope().isPresent() && call.getArguments().isEmpty())
                .filter(call -> TemporalTypes.active(call))
                .forEach(call -> Evidence.method(call).ifPresent(method -> total(scan, call, method)));
    }

    private static void total(Review scan, MethodCallExpr part, MethodDeclaration method) {
        Expression source = part.getScope().orElseThrow();
        String type = TemporalTypes.timeType(source);
        String name = part.getNameAsString();
        if (!"Duration".equals(type)) {
            return;
        }
        ValueOrigins values = new ValueOrigins(method);
        boolean pg = name.equals("toHoursPart") && postgresHours(method, part, values)
                && Evidence.inside(method).noneMatch(call -> Evidence.named(call, "toDays", "toDaysPart")
                && call.getScope().filter(scope -> values.same(source, scope)).isPresent());
        if (!pg && !returnedAsTotal(part, method, values)) {
            return;
        }
        if (bounded(source, name)) {
            return;
        }
        String advice = "Для всего интервала используйте " + name.replace("Part", "") + "()";
        scan.report(part, name + "() возвращает только компонент интервала. " + advice);
    }

    private static boolean postgresHours(MethodDeclaration method, MethodCallExpr call, ValueOrigins values) {
        return method.findAll(ObjectCreationExpr.class).stream().anyMatch(creation ->
                creation.getArguments().size() == 6 && creation.getType().getNameAsString().equals("PGInterval")
                        && TemporalTypes.is(creation, "org.postgresql.util.PGInterval")
                        && values.source(creation.getArgument(3)) == call);
    }

    private static boolean returnedAsTotal(MethodCallExpr call, MethodDeclaration method, ValueOrigins values) {
        String name = method.getNameAsString().toLowerCase(Locale.ROOT);
        String getter = call.getNameAsString().replace("Part", "");
        String unit = getter.substring(2).toLowerCase(Locale.ROOT);
        if (!(name.contains("total" + unit) || name.contains(unit + "between") || name.equals("to" + unit)
                || name.endsWith("in" + unit))) {
            return false;
        }
        return method.findAll(ReturnStmt.class).stream().anyMatch(exit -> !Nodes.isInNestedScope(exit, method)
                && exit.getExpression().map(values::source).orElse(null) == call);
    }

    private static boolean bounded(Expression source, String part) {
        Duration amount = TemporalContracts.duration(source);
        if (amount == null) {
            return false;
        }
        return switch (part) {
            case "toHoursPart" -> amount.toHours() == amount.toHoursPart();
            case "toMinutesPart" -> amount.toMinutes() == amount.toMinutesPart();
            case "toSecondsPart" -> amount.toSeconds() == amount.toSecondsPart();
            case "toMillisPart" -> amount.getSeconds() == 0;
            default -> false;
        };
    }

    public static void sign(Review scan) {
        scan.calls(PARTS.toArray(String[]::new)).filter(call -> call.getScope()
                .filter(scope -> TemporalTypes.timeType(scope).equals("Duration")).isPresent())
                .filter(call -> TemporalTypes.active(call))
                .forEach(call -> Evidence.method(call).ifPresent(method -> sign(scan, call, method)));
    }

    private static void sign(Review scan, MethodCallExpr part, MethodDeclaration method) {
        if (!(ValueOrigins.parent(part) instanceof BinaryExpr condition)
                || !(ValueOrigins.parent(condition) instanceof IfStmt choice) || choice.getElseStmt().isPresent()
                || condition.getOperator() != BinaryExpr.Operator.GREATER && condition.getOperator() != BinaryExpr.Operator.LESS) {
            return;
        }
        boolean left = Nodes.unwrap(condition.getLeft()) == part;
        boolean positive = left == (condition.getOperator() == BinaryExpr.Operator.GREATER);
        if (ValueOrigins.number(left ? condition.getRight() : condition.getLeft()) != 0
                || signKnown(part, positive, method)) {
            return;
        }
        if (choice.getThenStmt().findAll(AssignExpr.class).stream().noneMatch(assign ->
                assign.getOperator() == AssignExpr.Operator.ASSIGN && assign.getValue() instanceof MethodCallExpr read
                        && Evidence.sameReceiver(part, read) && read.getNameAsString().equals(part.getNameAsString())
                        && reassembled(method, choice, assign))) {
            return;
        }
        scan.report(condition, "При сборке интервала пропускается " + (positive ? "отрицательная" : "положительная")
                + " часть " + part.getNameAsString() + "(). Учитывайте оба знака или ограничьте входные данные");
    }

    private static boolean signKnown(MethodCallExpr part, boolean positive, MethodDeclaration method) {
        Expression scope = part.getScope().orElseThrow();
        Duration known = TemporalContracts.duration(scope);
        if (known != null) {
            return positive ? !known.isNegative() : !known.isPositive();
        }
        Expression value = LocalTypes.initialExpression(scope);
        if (value instanceof NameExpr name) {
            Set<Node> writes = ReachingDefinitions.of(method).definitionsOf(name).orElse(Set.of());
            if (writes.size() == 1 && writes.iterator().next() instanceof AssignExpr assignment) {
                value = LocalTypes.initialExpression(assignment.getValue());
            }
        }
        if (positive && value instanceof MethodCallExpr factory && Evidence.named(factory, "abs")) {
            return true;
        }
        return Guards.guardedByBranch(part, (expression, truth) -> expression instanceof MethodCallExpr test
                && Evidence.sameReceiver(part, test) && Evidence.named(test, "isNegative") && truth != positive);
    }

    private static boolean reassembled(MethodDeclaration method, IfStmt choice, AssignExpr write) {
        Node target = LocalTypes.findDeclaration(write.getTarget()).orElse(null);
        if (!(target instanceof VariableDeclarator variable)
                || variable.getInitializer().filter(initial -> ValueOrigins.number(initial) == 0).isEmpty()) {
            return false;
        }
        List<AssignExpr> assignments = method.findAll(AssignExpr.class);
        // Ещё одна запись может независимо обрабатывать отрицательную компоненту.
        if (assignments.stream().anyMatch(other -> other != write
                && LocalTypes.findDeclaration(other.getTarget()).orElse(null) == target)) {
            return false;
        }
        ReachingDefinitions flow = ReachingDefinitions.of(method);
        boolean postgres = method.findAll(ObjectCreationExpr.class).stream().anyMatch(result ->
                result.getType().getNameAsString().equals("PGInterval") && result.getArguments().size() == 6
                        && TemporalTypes.is(result, "org.postgresql.util.PGInterval")
                        && Evidence.before(choice, result) && !Nodes.isInNestedScope(result, method)
                        && result.getArguments().stream().skip(3).anyMatch(arg -> uses(arg, write, flow, 0)));
        return postgres || Evidence.inside(method).anyMatch(result -> Evidence.before(choice, result)
                && result.getNameAsString().startsWith("of") && TemporalTypes.on(result, "java.time.Duration")
                && result.getArguments().stream().anyMatch(arg -> uses(arg, write, flow, 0)));
    }

    private static boolean uses(Expression input, AssignExpr write, ReachingDefinitions flow, int depth) {
        if (depth >= 4) {
            return false;
        }
        Expression value = LocalTypes.initialExpression(input);
        if (value.isCastExpr()) {
            return uses(value.asCastExpr().getExpression(), write, flow, depth + 1);
        }
        if (!(value instanceof NameExpr name)) {
            return false;
        }
        for (Node definition : flow.definitionsOf(name).orElse(Set.of())) {
            if (definition == write) {
                return true;
            }
            if (definition instanceof AssignExpr assignment && Evidence.before(write, assignment)
                    && uses(assignment.getValue(), write, flow, depth + 1)) {
                return true;
            }
        }
        return false;
    }
}
