package ru.akvine.zond.rules.support.mongo;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Точка входа для синхронного и реактивного драйверов MongoDB. */
public final class MongoJava {
    private static final Set<String> CURSOR = Set.of("projection", "sort", "filter", "limit", "skip");
    private static final Set<String> CHAIN = Set.of("batchSize", "collation", "comment", "cursorType", "hint",
            "hintString", "max", "maxAwaitTime", "maxTime", "min", "noCursorTimeout", "partial", "returnKey",
            "showRecordId", "allowDiskUse", "let");
    private static final int MAX_CHAIN = 48;
    private final MongoNames names;
    private final SourceFile source;
    private final MongoChecks checks;

    private MongoJava(SourceFile source, MongoChecks checks) {
        this.source = source;
        this.checks = checks;
        this.names = new MongoNames(source);
    }

    public static void inspect(SourceFile source, MongoChecks checks) {
        boolean imported = source.unit().getImports().stream()
                .anyMatch(entry -> entry.getNameAsString().startsWith("com.mongodb."));
        if (!imported && source.nodesOf(ClassOrInterfaceType.class).stream()
                .noneMatch(type -> type.getNameAsString().equals("MongoCollection")
                        || type.getNameAsString().equals("MongoDatabase"))) {
            return;
        }
        MongoJava reader = new MongoJava(source, checks);
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            reader.method(call);
        }
    }

    private void method(MethodCallExpr call) {
        if (call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return;
        }
        String method = call.getNameAsString();
        Expression receiver = call.getScope().get();
        if (MongoOperations.supported(method) && collection(receiver)) {
            int start = names.driverType(call.getArgument(0), "ClientSession") ? 1 : 0;
            MongoExpressions values = new MongoExpressions(names, call);
            List<YamlNode> args = new ArrayList<>();
            for (int i = start; i < call.getArguments().size() && args.size() < 3; i++) {
                args.add(values.value(call.getArgument(i)));
            }
            MongoOperations.collection(method, args, checks.at(source, call));
        } else if (CURSOR.contains(method) && cursor(receiver) && !overridden(call)) {
            YamlNode argument = new MongoExpressions(names, call).value(call.getArgument(0));
            if (method.equals("projection")) {
                MongoProjection.project(argument, false, unfiltered(call), checks.at(source, call.getName()));
            } else {
                MongoOperations.cursor(method, argument, materialized(call), checks.at(source, call.getName()));
                if (method.equals("sort")) {
                    sortPlan(call, argument);
                }
            }
        }
    }

    private void sortPlan(MethodCallExpr sort, YamlNode order) {
        MethodCallExpr member = (MethodCallExpr) Nodes.outerCall(sort);
        MethodCallExpr hint = null;
        MethodCallExpr filter = null;
        for (int step = 0; step < MAX_CHAIN; step++) {
            String name = member.getNameAsString();
            if (name.equals("hint") && hint == null) {
                hint = member;
            } else if (name.equals("filter") && filter == null) {
                filter = member;
            } else if (name.equals("hintString") || name.equals("collation") || name.equals("min")
                    || name.equals("max") || name.equals("explain")) {
                return;
            } else if (name.equals("find")) {
                if (hint == null || hint.getArguments().size() != 1) {
                    return;
                }
                MongoExpressions values = new MongoExpressions(names, member);
                YamlNode query = YamlNode.map(1, Map.of());
                if (filter != null && !filter.getArguments().isEmpty()) {
                    query = values.value(filter.getArgument(0));
                } else {
                    int start = !member.getArguments().isEmpty()
                            && names.driverType(member.getArgument(0), "ClientSession") ? 1 : 0;
                    if (member.getArguments().size() > start && !member.getArgument(start).isClassExpr()) {
                        query = values.value(member.getArgument(start));
                    }
                }
                MongoSortPlan.check(query, order, values.value(hint.getArgument(0)), checks.at(source, sort.getName()));
                return;
            }
            Expression scope = member.getScope().map(LocalTypes::initialExpression).orElse(null);
            if (!(scope instanceof MethodCallExpr next)) {
                return;
            }
            member = next;
        }
    }

    private static boolean unfiltered(MethodCallExpr projection) {
        Node node = projection;
        while (node.getParentNode().orElse(null) instanceof MethodCallExpr next && next.getScope().orElse(null) == node) {
            if (next.getNameAsString().equals("filter")) {
                return false;
            }
            node = next;
        }
        Expression scope = projection.getScope().orElse(null);
        while (scope instanceof MethodCallExpr call) {
            if (call.getNameAsString().equals("filter")) {
                return false;
            }
            if (call.getNameAsString().equals("find")) {
                return call.getArguments().isEmpty();
            }
            scope = call.getScope().orElse(null);
        }
        return false;
    }

    private boolean collection(Expression value) {
        Expression target = LocalTypes.initialExpression(value);
        if (target instanceof MethodCallExpr call && call.getNameAsString().equals("getCollection")
                && call.getScope().isPresent() && names.driverType(call.getScope().get(), "MongoDatabase")) {
            return true;
        }
        return names.driverType(value, "MongoCollection") || value != target && names.driverType(target, "MongoCollection");
    }

    private boolean cursor(Expression value) {
        Expression target = value;
        for (int step = 0; step < MAX_CHAIN; step++) {
            if (names.driverType(target, "FindIterable") || names.driverType(target, "FindPublisher")) {
                return true;
            }
            target = LocalTypes.initialExpression(target);
            if (!(target instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
                return false;
            }
            String name = call.getNameAsString();
            target = call.getScope().get();
            if (name.equals("find")) {
                return collection(target);
            }
            if (!CURSOR.contains(name) && !CHAIN.contains(name)) {
                return false;
            }
        }
        return false;
    }

    private static boolean overridden(MethodCallExpr call) {
        Node node = call;
        while (node.getParentNode().orElse(null) instanceof MethodCallExpr next && next.getScope().orElse(null) == node) {
            if (next.getNameAsString().equals(call.getNameAsString())) {
                return true;
            }
            if (!CHAIN.contains(next.getNameAsString()) && !CURSOR.contains(next.getNameAsString())) {
                return false;
            }
            node = next;
        }
        return false;
    }

    private static boolean materialized(MethodCallExpr call) {
        Node node = call;
        while (node.getParentNode().orElse(null) instanceof MethodCallExpr next && next.getScope().orElse(null) == node) {
            String name = next.getNameAsString();
            if (name.equals("into") || name.equals("toList") || name.equals("collectList")) {
                return true;
            }
            if (!CHAIN.contains(name) && !CURSOR.contains(name) && !name.equals("map")) {
                return false;
            }
            node = next;
        }
        return false;
    }
}
