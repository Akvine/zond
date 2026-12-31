package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MaterializedResults;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamDemand;

import java.util.Set;

/** Проверяет, что после groupingBy не читают сами элементы списка, его порядок или идентичность. */
public final class GroupedLists {
    private static final String COLLECTORS = "java.util.stream.Collectors";
    private static final Set<String> MAPPERS = Set.of("map", "mapToInt", "mapToLong", "mapToDouble",
            "forEach", "forEachOrdered", "anyMatch", "noneMatch", "allMatch");
    private static final Set<String> COUNTS = Set.of("summarizingInt", "summarizingLong", "summingInt",
            "summingLong", "averagingInt", "averagingLong");

    private GroupedLists() {
    }

    public static boolean counted(MethodCallExpr collect) {
        if (!collect.getNameAsString().equals("collect") || collect.getArguments().size() != 1
                || !(LocalTypes.initialExpression(collect.getArgument(0)) instanceof MethodCallExpr grouping)
                || !grouping(grouping)) {
            return false;
        }
        int count = grouping.getArguments().size();
        if (count > 1) {
            Expression downstream = LocalTypes.initialExpression(grouping.getArgument(count - 1));
            if (downstream instanceof MethodCallExpr finisher && finisher.getNameAsString().equals("collectingAndThen")
                    && finisher.getArguments().size() == 2 && LibrarySymbols.on(finisher, COLLECTORS)) {
                return lists(finisher.getArgument(0)) && readsSize(finisher.getArgument(1), false);
            }
            if (!lists(downstream)) {
                return false;
            }
        }
        return readsCounts(MaterializedResults.use(collect));
    }

    public static boolean grouping(MethodCallExpr call) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        return count >= 1 && count <= 3 && (name.equals("groupingBy") || name.equals("groupingByConcurrent"))
                && LibrarySymbols.on(call, COLLECTORS);
    }

    public static boolean lists(Expression downstream) {
        if (MaterializedResults.listCollector(downstream)) {
            return true;
        }
        if (!(LocalTypes.initialExpression(downstream) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("mapping") || call.getArguments().size() != 2
                || !LibrarySymbols.on(call, COLLECTORS) || !MaterializedResults.listCollector(call.getArgument(1))) {
            return false;
        }
        return Nodes.unwrap(call.getArgument(0)) instanceof MethodCallExpr identity
                && identity.getNameAsString().equals("identity") && identity.getArguments().isEmpty()
                && LibrarySymbols.on(identity, "java.util.function.Function");
    }

    public static boolean readsCounts(Expression map) {
        MethodCallExpr access = MaterializedResults.receiverCall(map);
        if (access == null) {
            return false;
        }
        String method = access.getNameAsString();
        if (method.equals("forEach") && access.getArguments().size() == 1
                && Nodes.unwrap(access.getArgument(0)) instanceof LambdaExpr action && action.getParameters().size() == 2) {
            return onlySizes(action.getParameter(1), action.getBody(), false);
        }
        if (method.equals("get") && access.getArguments().size() == 1
                || method.equals("getOrDefault") && access.getArguments().size() == 2
                && IterationBounds.upperBound(access.getArgument(1), 8) == 0) {
            return size(MaterializedResults.use(access));
        }
        boolean entries = method.equals("entrySet");
        if ((!entries && !method.equals("values")) || !access.getArguments().isEmpty()) {
            return false;
        }
        Expression read = MaterializedResults.use(access);
        if (read == null) {
            return false;
        }
        if (read.getParentNode().orElse(null) instanceof ForEachStmt loop && loop.getIterable() == read) {
            return onlySizes(loop.getVariable().getVariable(0), loop.getBody(), entries);
        }
        MethodCallExpr consumer = MaterializedResults.receiverCall(read);
        if (consumer != null && consumer.getArguments().isEmpty()
                && (consumer.getNameAsString().equals("stream") || consumer.getNameAsString().equals("parallelStream"))) {
            consumer = StreamDemand.nextCall(consumer);
        }
        return consumer != null && transform(consumer, entries);
    }

    public static boolean transform(MethodCallExpr consumer, boolean entries) {
        if (consumer.getArguments().size() != 1) {
            return false;
        }
        Expression function = LocalTypes.initialExpression(consumer.getArgument(0));
        if (MAPPERS.contains(consumer.getNameAsString())) {
            return readsSize(function, entries);
        }
        if (!consumer.getNameAsString().equals("collect") || !(function instanceof MethodCallExpr collector)
                || !LibrarySymbols.on(collector, COLLECTORS)) {
            return false;
        }
        if (COUNTS.contains(collector.getNameAsString()) && collector.getArguments().size() == 1) {
            return readsSize(collector.getArgument(0), entries);
        }
        return entries && collector.getNameAsString().equals("toMap") && collector.getArguments().size() >= 2
                && keyOnly(collector.getArgument(0)) && readsSize(collector.getArgument(1), true);
    }

    public static boolean keyOnly(Expression action) {
        Expression function = LocalTypes.initialExpression(action);
        if (function instanceof MethodReferenceExpr reference) {
            return reference.getIdentifier().equals("getKey") && reference.getScope().toString().endsWith("Entry");
        }
        return function instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                && lambda.getExpressionBody().orElse(null) instanceof MethodCallExpr call
                && call.getNameAsString().equals("getKey") && call.getArguments().isEmpty()
                && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == lambda.getParameter(0);
    }

    public static boolean readsSize(Expression action, boolean entries) {
        Expression function = LocalTypes.initialExpression(action);
        if (function instanceof MethodReferenceExpr reference && !entries) {
            String type = reference.getScope().toString();
            return reference.getIdentifier().equals("size") && (type.equals("List") || type.equals("Collection")
                    || type.equals("java.util.List") || type.equals("java.util.Collection"));
        }
        return function instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                && onlySizes(lambda.getParameter(0), lambda.getBody(), entries);
    }

    public static boolean onlySizes(Node declaration, Node body, boolean entries) {
        String name = declaration instanceof Parameter parameter ? parameter.getNameAsString()
                : ((VariableDeclarator) declaration).getNameAsString();
        if (body.findFirst(MethodReferenceExpr.class, reference -> reference.getScope().toString().equals(name)).isPresent()) {
            return false;
        }
        boolean counted = false;
        for (NameExpr use : body.findAll(NameExpr.class, value -> value.getNameAsString().equals(name))) {
            if (LocalTypes.findDeclaration(use).orElse(null) != declaration) {
                continue;
            }
            Expression values = use;
            if (entries) {
                MethodCallExpr read = MaterializedResults.receiverCall(use);
                if (read == null || !read.getArguments().isEmpty()) {
                    return false;
                }
                if (read.getNameAsString().equals("getKey")) {
                    continue;
                }
                if (!read.getNameAsString().equals("getValue")) {
                    return false;
                }
                values = read;
            }
            if (!size(values)) {
                return false;
            }
            counted = true;
        }
        return counted;
    }

    public static boolean size(Expression list) {
        MethodCallExpr call = MaterializedResults.receiverCall(list);
        return call != null && call.getNameAsString().equals("size") && call.getArguments().isEmpty();
    }
}
