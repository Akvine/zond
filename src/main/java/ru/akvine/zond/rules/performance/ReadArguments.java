package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JdbcBindings;
import ru.akvine.zond.rules.support.JdbcClientCall;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Разворачивает явные группы параметров в типизированные узлы с известным числом элементов. */
public final class ReadArguments {
    private static final Set<String> FACTORIES = Set.of("List", "Set", "Map", "Arrays", "Collections");
    private static final int MAX_ARGUMENTS = 96;
    private static final int MAX_DEPTH = 8;

    private ReadArguments() {
    }

    public static List<ReadValue> of(MethodCallExpr call, int start, MethodDeclaration summary) {
        List<ReadValue> values = new ArrayList<>();
        for (int index = start; index < call.getArguments().size(); index++) {
            if (!add(call.getArgument(index), summary, values, 0)) {
                return null;
            }
        }
        return values;
    }

    public static List<ReadValue> client(JdbcBindings bindings, JdbcClientCall command, MethodDeclaration summary) {
        if (bindings == null) {
            return null;
        }
        List<ReadValue> result = new ArrayList<>();
        if (!group("mapper", command.query().getArguments(), summary, result, 0)
                || !group("input", bindings.positional(), summary, result, 0)) {
            return null;
        }
        for (String name : bindings.named().keySet().stream().sorted().toList()) {
            result.add(new ReadValue("=parameter:" + name, ""));
            if (!add(bindings.named().get(name), summary, result, 0)) {
                return null;
            }
        }
        if (bindings.limit() != null) {
            result.add(new ReadValue("=rowLimit", ""));
            if (!add(bindings.limit(), summary, result, 0)) {
                return null;
            }
        }
        return result;
    }

    public static boolean add(Expression expression, MethodDeclaration summary, List<ReadValue> values, int depth) {
        if (depth > MAX_DEPTH || values.size() >= MAX_ARGUMENTS) {
            return false;
        }
        Expression source = Nodes.unwrap(expression);
        if (source instanceof MethodCallExpr call && call.getScope().isPresent()) {
            Expression scope = Nodes.unwrap(call.getScope().get());
            if (scope.isNameExpr() && FACTORIES.contains(scope.asNameExpr().getNameAsString())
                    && Evidence.named(call, "of", "asList", "singletonMap", "singleton", "singletonList")
                    && LibrarySymbols.on(call, "java.util." + scope.asNameExpr().getNameAsString())) {
                return group(scope + "." + call.getNameAsString(), call.getArguments(), summary, values, depth);
            }
            if (call.getNameAsString().equals("addValue") && (scope.isMethodCallExpr() || scope.isObjectCreationExpr())) {
                return add(scope, summary, values, depth + 1)
                        && group("addValue", call.getArguments(), summary, values, depth);
            }
        }
        if (source instanceof ObjectCreationExpr init && init.getAnonymousClassBody().isEmpty()
                && init.getType().getNameAsString().equals("MapSqlParameterSource")
                && LibraryTypes.compatible(init.getType(), "org.springframework.jdbc.core.namedparam.MapSqlParameterSource")) {
            return group("MapSqlParameterSource", init.getArguments(), summary, values, depth);
        }
        if (source.isArrayCreationExpr() && source.asArrayCreationExpr().getInitializer().isPresent()) {
            return group(source.asArrayCreationExpr().getElementType() + "[]",
                    source.asArrayCreationExpr().getInitializer().get().getValues(), summary, values, depth);
        }
        ReadValue value = ReadSnapshot.capture(source, summary).orElse(null);
        return value != null && values.add(value);
    }

    public static boolean fillsParameters(MethodCallExpr call) {
        if (!call.getNameAsString().equals("addValue") && !call.getNameAsString().equals("addValues")) {
            return false;
        }
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        for (int step = 0; step < MAX_DEPTH && scope instanceof MethodCallExpr parent
                && Evidence.named(parent, "addValue", "addValues"); step++) {
            scope = parent.getScope().map(Nodes::unwrap).orElse(null);
        }
        return scope instanceof ObjectCreationExpr init && init.getType().getNameAsString().equals("MapSqlParameterSource")
                || scope != null && LibraryTypes.matches(scope, Set.of("MapSqlParameterSource"));
    }

    public static boolean group(String factory, List<Expression> args, MethodDeclaration summary,
                                List<ReadValue> values, int depth) {
        values.add(new ReadValue("=group:" + factory + ":" + args.size(), ""));
        for (Expression arg : args) {
            if (!add(arg, summary, values, depth + 1)) {
                return false;
            }
        }
        return true;
    }
}
