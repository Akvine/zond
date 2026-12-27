package ru.akvine.zond.rules.support.time;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class TemporalTypes {
    private static final Set<String> TIMES = Set.of("Instant", "LocalDate", "LocalTime", "LocalDateTime", "Period",
            "Duration", "OffsetTime", "OffsetDateTime", "ZonedDateTime", "Year", "YearMonth", "MonthDay");

    private static final String CHRONO = "java.time.temporal.ChronoUnit";
    private static final Map<String, ChronoUnit> UNITS = Arrays.stream(ChronoUnit.values())
            .collect(Collectors.toUnmodifiableMap(ChronoUnit::name, Function.identity()));

    private TemporalTypes() {
    }

    public static boolean active(Node node) {
        return !TestClasses.isInside(node) && Nodes.enclosingCallable(node)
                .filter(root -> ConstantValues.isUnreachable(node, root)).isEmpty();
    }

    public static boolean on(MethodCallExpr call, String owner) {
        return LibrarySymbols.on(call, owner);
    }

    public static boolean constantOwner(Expression input, String owner) {
        return LibrarySymbols.constantOwner(input, owner);
    }

    public static ChronoUnit chrono(Expression unit) {
        ChronoUnit code = UNITS.get(constantName(unit));
        return code != null && constantOwner(unit, CHRONO) ? code : null;
    }

    public static String factoryType(MethodCallExpr call) {
        String owner = Evidence.receiver(call);
        String name = owner.startsWith("java.time.") ? owner.substring("java.time.".length()) : owner;
        if (TIMES.contains(name) && on(call, "java.time." + name)) {
            return name;
        }
        return "";
    }

    public static boolean is(Expression expression, String owner) {
        String name = owner.substring(owner.lastIndexOf('.') + 1);
        Expression receiver = Nodes.unwrap(expression);
        if (receiver instanceof ObjectCreationExpr creation && creation.getType().getNameAsString().equals(name)) {
            return LibraryTypes.compatible(receiver, name, owner);
        }
        return LocalTypes.typeOf(receiver).filter(name::equals).isPresent()
                && LibraryTypes.compatible(receiver, name, owner);
    }

    public static String timeType(Expression input) {
        Expression value = Nodes.unwrap(input);
        for (int step = 0; step < 6; step++) {
            String name = LocalTypes.typeOf(value).orElse("");
            if (TIMES.contains(name)) {
                return LibraryTypes.compatible(value, name, "java.time." + name) ? name : "";
            }
            if (value instanceof FieldAccessExpr field) {
                String type = Nodes.text(field.getScope()).replace("java.time.", "");
                if (TIMES.contains(type) && constantOwner(field, "java.time." + type)) {
                    return type;
                }
            }
            if (!(value instanceof MethodCallExpr call)) {
                break;
            }
            String type = factoryType(call);
            if (!type.isEmpty()) {
                return type;
            }
            String method = call.getNameAsString();
            if (call.getScope().isEmpty() || !(method.startsWith("plus") || method.startsWith("minus")
                    || method.startsWith("with") || method.equals("truncatedTo"))) {
                break;
            }
            value = Nodes.unwrap(call.getScope().orElseThrow());
        }
        return "";
    }

    public static String constantName(Expression expression) {
        return LibrarySymbols.constantName(expression);
    }

    public static String literal(Expression expression) {
        return ConstantValues.evaluate(expression).filter(String.class::isInstance)
                .map(String.class::cast).filter(text -> text.length() <= 256).orElse("");
    }
}
