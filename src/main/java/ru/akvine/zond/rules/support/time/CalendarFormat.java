package ru.akvine.zond.rules.support.time;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Отслеживает сам форматтер, включая последний withResolverStyle и перебор списка доступных шаблонов. */
public record CalendarFormat(String pattern, ResolverStyle style) {
    private static final Pattern QUOTED = Pattern.compile("'[^']*'");
    private static final String TYPE = "java.time.format.DateTimeFormatter";
    private static final Set<String> STYLES = Set.of("LENIENT", "SMART", "STRICT");

    public static List<CalendarFormat> alternatives(Expression expression) {
        return resolve(Nodes.unwrap(expression), null, 0);
    }

    private static List<CalendarFormat> resolve(Expression expression, ResolverStyle selected, int depth) {
        if (depth >= 8) {
            return List.of();
        }
        Expression current = origin(expression);
        if (current instanceof MethodCallExpr call) {
            if (Evidence.named(call, "ofPattern") && TemporalTypes.on(call, TYPE) && !call.getArguments().isEmpty()) {
                String pattern = TemporalTypes.literal(call.getArgument(0));
                if (!pattern.isEmpty()) {
                    String fields = QUOTED.matcher(pattern).replaceAll("");
                    return List.of(new CalendarFormat(fields, selected == null ? ResolverStyle.SMART : selected));
                }
            }
            if (Evidence.named(call, "toFormatter") && call.getScope().isPresent()) {
                return fromBuilder(call.getScope().orElseThrow(), selected);
            }
            if (call.getScope().isPresent() && call.getArguments().size() == 1) {
                if (Evidence.named(call, "withResolverStyle")) {
                    String value = TemporalTypes.constantName(call.getArgument(0));
                    if (selected == null && (!STYLES.contains(value) || !TemporalTypes.constantOwner(
                            call.getArgument(0), "java.time.format.ResolverStyle"))) {
                        return List.of();
                    }
                    ResolverStyle style = selected == null ? ResolverStyle.valueOf(value) : selected;
                    return resolve(call.getScope().orElseThrow(), style, depth + 1);
                }
                if (Evidence.named(call, "withLocale", "withZone", "withDecimalStyle")) {
                    return resolve(call.getScope().orElseThrow(), selected, depth + 1);
                }
            }
        }
        if (current.isNameExpr()) {
            Node variable = LocalTypes.findDeclaration(current).orElse(null);
            ForEachStmt loop = variable == null ? null : variable.findAncestor(ForEachStmt.class).orElse(null);
            if (loop != null && Nodes.isInside(variable, loop.getVariable())
                    && origin(loop.getIterable()) instanceof MethodCallExpr list
                    && (Evidence.named(list, "of") && TemporalTypes.on(list, "java.util.List")
                    || Evidence.named(list, "asList") && TemporalTypes.on(list, "java.util.Arrays"))) {
                List<CalendarFormat> formats = new ArrayList<>();
                for (Expression item : list.getArguments()) {
                    formats.addAll(resolve(item, selected, depth + 1));
                    if (formats.size() > 64) {
                        break;
                    }
                }
                return List.copyOf(formats);
            }
        }
        return List.of();
    }

    // parseStrict управляет синтаксисом, режим разрешения даты меняет только withResolverStyle.
    private static List<CalendarFormat> fromBuilder(Expression expression, ResolverStyle selected) {
        Expression value = Nodes.unwrap(expression);
        StringBuilder fields = new StringBuilder();
        for (int step = 0; step < 12 && value instanceof MethodCallExpr call; step++) {
            if (call.getScope().isEmpty()) {
                return List.of();
            }
            if (Evidence.named(call, "appendPattern") && call.getArguments().size() == 1) {
                String pattern = TemporalTypes.literal(call.getArgument(0));
                if (pattern.isEmpty()) {
                    return List.of();
                }
                fields.append(QUOTED.matcher(pattern).replaceAll(""));
            } else if (!Evidence.named(call, "appendLiteral", "parseStrict", "parseLenient",
                    "parseCaseInsensitive", "parseCaseSensitive")) {
                // У других звеньев, включая parseDefaulting, может быть собственная семантика года и эры.
                return List.of();
            }
            value = Nodes.unwrap(call.getScope().orElseThrow());
        }
        if (fields.isEmpty() || !(value instanceof ObjectCreationExpr builder)
                || !TemporalTypes.is(builder, "java.time.format.DateTimeFormatterBuilder")) {
            return List.of();
        }
        return List.of(new CalendarFormat(fields.toString(), selected == null ? ResolverStyle.SMART : selected));
    }

    private static Expression origin(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        Node declaration = LocalTypes.findDeclaration(value).orElse(null);
        if (declaration instanceof VariableDeclarator variable && variable.getInitializer().isPresent()
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                && field.isFinal() && !ConstantValues.isReassigned(variable)) {
            return Nodes.unwrap(variable.getInitializer().orElseThrow());
        }
        return value;
    }

    public boolean strictYearWithoutEra() {
        return style == ResolverStyle.STRICT && pattern.contains("y") && !pattern.contains("u")
                && !pattern.contains("G") && !pattern.contains("Y");
    }

    public boolean normalizesDay() {
        return style != ResolverStyle.STRICT && pattern.contains("d")
                && (pattern.contains("M") || pattern.contains("L"));
    }
}
