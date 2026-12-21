package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.flow.IntegralRange;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.IntSummaryStatistics;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** Границы результатов библиотечных вызовов, которые зависят от перегрузки или единицы измерения. */
public final class NarrowingLibraryCalls {
    private static final Set<String> TEXT = Set.of("String", "StringBuilder", "StringBuffer", "CharSequence");
    private static final Set<String> RANDOM = Set.of("Random", "SecureRandom", "ThreadLocalRandom",
            "SplittableRandom", "RandomGenerator");
    private static final Set<String> UNITS = Set.of("DAYS", "HOURS", "MINUTES", "SECONDS",
            "MILLISECONDS", "MICROSECONDS", "NANOSECONDS");

    private NarrowingLibraryCalls() {
    }

    public static boolean isTimeConversion(MethodCallExpr call) {
        return call.getArguments().size() == 1 && call.getNameAsString().startsWith("to")
                && result(call, IntegralRange.full(true)) != null;
    }

    public static IntegralRange result(MethodCallExpr call, IntegralRange argument) {
        if (call.getArguments().size() != 1 || call.getScope().isEmpty()) {
            return null;
        }
        Expression scope = call.getScope().get();
        String name = call.getNameAsString();
        if (name.equals("getNumericValue") && MethodCalls.isStaticCallOn(call, "java.lang.Character")
                && isChar(Nodes.unwrap(call.getArgument(0)))) {
            return CharDomain.RANGE;
        }
        if (name.equals("nextInt") && !argument.wide() && argument.max() > 0
                && LibraryTypes.matches(scope, RANDOM) && !Types.isDeclaredInProject(call)) {
            return IntegralRange.of(0, argument.max() - 1, false);
        }
        TimeUnit target = switch (name) {
            case "toNanos" -> TimeUnit.NANOSECONDS;
            case "toMicros" -> TimeUnit.MICROSECONDS;
            case "toMillis" -> TimeUnit.MILLISECONDS;
            case "toSeconds" -> TimeUnit.SECONDS;
            case "toMinutes" -> TimeUnit.MINUTES;
            case "toHours" -> TimeUnit.HOURS;
            case "toDays" -> TimeUnit.DAYS;
            default -> null;
        };
        if (target == null) {
            return null;
        }
        TimeUnit unit = unit(scope);
        if (unit == null || Types.isDeclaredInProject(call)) {
            return null;
        }
        // Преобразования TimeUnit монотонны, при переполнении возвращают ближайший предел long.
        return IntegralRange.of(target.convert(argument.min(), unit), target.convert(argument.max(), unit), true);
    }

    private static boolean isChar(Expression expression) {
        if (expression instanceof MethodCallExpr call && call.getNameAsString().equals("charAt")
                && call.getScope().isPresent()) {
            Expression scope = call.getScope().get();
            return LibraryTypes.matches(scope, TEXT) && !Types.isDeclaredInProject(call);
        }
        return LocalTypes.typeOf(expression).filter("char"::equals).isPresent();
    }

    private static TimeUnit unit(Expression scope) {
        String name = MethodCalls.receiverName(scope);
        if (!UNITS.contains(name) || LocalTypes.findDeclaration(scope).isPresent()) {
            return null;
        }
        String owner = TimeUnit.class.getName();
        CompilationUnit unit = scope.findCompilationUnit().orElse(null);
        if (unit == null) {
            return null;
        }
        if (scope.isNameExpr() && unit.getImports().stream().anyMatch(item -> item.isStatic()
                && (item.getNameAsString().equals(owner + "." + name)
                || item.isAsterisk() && item.getNameAsString().equals(owner)))) {
            return TimeUnit.valueOf(name);
        }
        if (scope.isFieldAccessExpr()) {
            Expression receiver = scope.asFieldAccessExpr().getScope();
            if (Nodes.text(receiver).equals(owner) || Nodes.text(receiver).equals("TimeUnit")
                    && LocalTypes.findDeclaration(receiver).isEmpty()
                    && unit.getImports().stream().anyMatch(item -> item.getNameAsString().equals(owner)
                    || item.isAsterisk() && item.getNameAsString().equals("java.util.concurrent"))) {
                return TimeUnit.valueOf(name);
            }
        }
        return null;
    }

    /** Только перегрузка char. У дополнительных кодовых точек Unicode числовые значения могут быть больше. */
    public static final class CharDomain {
        private static final IntegralRange RANGE = bounds();

        private CharDomain() {
        }

        private static IntegralRange bounds() {
            IntSummaryStatistics values = IntStream.rangeClosed(Character.MIN_VALUE, Character.MAX_VALUE)
                    .map(code -> Character.getNumericValue((char) code)).summaryStatistics();
            return IntegralRange.of(values.getMin(), values.getMax(), false);
        }
    }
}
