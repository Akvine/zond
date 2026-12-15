package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ArrayTextArguments {
    private static final Set<String> BUILDERS = Set.of("StringBuilder", "StringBuffer");
    private static final Pattern CONVERSION = Pattern.compile(
            "%(?:(\\d+)\\$)?([-#+ 0,(<]*)\\d*(?:\\.\\d+)?([tT]?)([a-zA-Z%])");

    private ArrayTextArguments() {
    }

    public static List<Expression> arraysRenderedAsObjects(MethodCallExpr call) {
        if (call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return List.of();
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        return switch (call.getNameAsString()) {
            case "append" -> call.getArguments().size() == 1 && LibraryTypes.matches(scope, BUILDERS)
                    && isArray(call.getArgument(0)) && !type(call.getArgument(0)).equals("char[]")
                    ? List.of(call.getArgument(0)) : List.of();
            case "format", "printf" -> formatted(call, scope);
            case "formatted" -> formatArguments(call, scope, 0);
            case "join" -> joined(call, scope);
            default -> List.of();
        };
    }

    public static List<Expression> joined(MethodCallExpr call, Expression scope) {
        int count = call.getArguments().size();
        if (count < 3 || !LibraryTypes.matches(scope, Set.of("Joiner"))) {
            return List.of();
        }
        // У Guava первые два аргумента фиксированы, остальные составляют Object... .
        List<Expression> problems = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Expression argument = call.getArgument(i);
            if (isArray(argument) && !(count == 3 && i == 2 && isReferenceArray(argument))) {
                problems.add(argument);
            }
        }
        return problems;
    }

    public static List<Expression> formatted(MethodCallExpr call, Expression scope) {
        if (!MethodCalls.isStaticCallOn(call, "java.lang.String")
                && !LibraryTypes.matches(scope, Set.of("PrintStream", "PrintWriter", "Formatter"))
                && !scope.toString().equals("System.out") && !scope.toString().equals("System.err")) {
            return List.of();
        }
        int format = LibraryTypes.matches(call.getArgument(0), Set.of("Locale")) ? 1 : 0;
        if (call.getArguments().size() <= format + 1) {
            return List.of();
        }
        return formatArguments(call, Nodes.unwrap(call.getArgument(format)), format + 1);
    }

    public static List<Expression> formatArguments(MethodCallExpr call, Expression format, int first) {
        if (!format.isStringLiteralExpr()) {
            return List.of();
        }
        if (call.getArguments().size() == first + 1 && isReferenceArray(call.getArgument(first))) {
            return List.of();
        }
        Matcher matcher = CONVERSION.matcher(format.asStringLiteralExpr().asString());
        int ordinary = 0;
        int previous = -1;
        Set<Integer> rendered = new LinkedHashSet<>();
        while (matcher.find()) {
            String conversion = matcher.group(4);
            if (conversion.equals("%") || conversion.equals("n")) {
                continue;
            }
            if (matcher.group(2).contains("<")) {
                if (previous < 0) {
                    return List.of();
                }
            } else if (matcher.group(1) != null) {
                try {
                    previous = Integer.parseInt(matcher.group(1)) - 1;
                } catch (NumberFormatException invalidIndex) {
                    return List.of();
                }
            } else {
                previous = ordinary++;
            }
            if (previous < 0 || previous >= call.getArguments().size() - first) {
                return List.of();
            }
            if (matcher.group(3).isEmpty() && conversion.equalsIgnoreCase("s")) {
                rendered.add(first + previous);
            }
        }
        return rendered.stream().map(call::getArgument).filter(ArrayTextArguments::isArray).toList();
    }

    /** В тернарном выражении массив может быть приведён к Object из-за типа второй ветви. */
    public static Expression renderedArray(Expression expression, boolean acceptsChars) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof ConditionalExpr choice) {
            boolean charOverload = acceptsChars && charArrayOrNull(choice.getThenExpr())
                    && charArrayOrNull(choice.getElseExpr());
            Boolean known = ConstantValues.condition(choice.getCondition()).orElse(null);
            if (!Boolean.FALSE.equals(known)) {
                Expression thenArray = renderedArray(choice.getThenExpr(), charOverload);
                if (thenArray != null) {
                    return thenArray;
                }
            }
            return Boolean.TRUE.equals(known) ? null : renderedArray(choice.getElseExpr(), charOverload);
        }
        String type = type(value);
        return type.endsWith("[]") && !(acceptsChars && type.equals("char[]")) ? value : null;
    }

    public static boolean charArrayOrNull(Expression expression) {
        return Nodes.unwrap(expression).isNullLiteralExpr() || type(expression).equals("char[]");
    }

    public static boolean isReferenceArray(Expression expression) {
        String type = type(expression);
        return type.endsWith("[]") && !Set.of("int[]", "short[]", "byte[]", "long[]",
                "double[]", "float[]", "char[]", "boolean[]").contains(type);
    }

    public static boolean isArray(Expression expression) {
        return type(expression).endsWith("[]");
    }

    public static String type(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("getStackTrace")
                && call.getArguments().isEmpty() && call.getScope().filter(scope -> LibraryTypes.matches(scope,
                Set.of("Thread", "Throwable", "Exception", "RuntimeException", "Error"))).isPresent()) {
            return "StackTraceElement[]";
        }
        if (value.isArrayCreationExpr()) {
            return value.asArrayCreationExpr().getElementType().asString()
                    + "[]".repeat(value.asArrayCreationExpr().getLevels().size());
        }
        return LocalTypes.typeOf(value).orElse("");
    }
}
