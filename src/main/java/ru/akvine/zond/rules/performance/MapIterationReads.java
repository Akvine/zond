package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

public final class MapIterationReads {
    private static final Set<String> WRITES = Set.of("put", "putAll", "putIfAbsent", "merge", "compute",
            "computeIfAbsent", "computeIfPresent", "clear", "remove", "replace", "replaceAll");
    private final List<SourceFile> sources;
    private CallGraph graph;

    public MapIterationReads(List<SourceFile> sources) {
        this.sources = sources;
    }

    public boolean reads(IteratedMap map, Node element, Node body) {
        if (ConstantValues.isReassigned(element)) {
            return false;
        }
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (Nodes.isInNestedScope(call, body) || ConstantValues.isUnreachable(call, null)) {
                continue;
            }
            if (read(call) && map.key(element, call.getArgument(0)) && map.same(call.getScope().orElseThrow())
                    || delegated(call, map, element)) {
                if (!changed(body, map, element, call) && (!(body.getParentNode().orElse(null) instanceof ForEachStmt)
                        || !Loops.endsIteration(call))) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean read(MethodCallExpr call) {
        return call.getScope().isPresent() && (call.getNameAsString().equals("get") && call.getArguments().size() == 1
                || call.getNameAsString().equals("getOrDefault") && call.getArguments().size() == 2);
    }

    public static boolean changed(Node body, IteratedMap map, Node element, MethodCallExpr use) {
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (call.getScope().isEmpty() || Nodes.isInside(use, call) || !Evidence.before(call, use)) {
                continue;
            }
            Expression receiver = call.getScope().orElseThrow();
            if (WRITES.contains(call.getNameAsString()) && map.same(receiver)) {
                return true;
            }
            if (map.entries() && call.getNameAsString().equals("setValue")
                    && LocalTypes.aliasRoot(receiver).orElse(null) == element) {
                return true;
            }
        }
        return false;
    }

    /** Проверяем короткие обёртки вида value(map, key), включая перестановку аргументов. */
    public boolean delegated(MethodCallExpr call, IteratedMap map, Node element) {
        if (call.getArguments().size() < 2) {
            return false;
        }
        int key = -1;
        int owner = -1;
        for (int i = 0; i < call.getArguments().size(); i++) {
            Expression argument = call.getArgument(i);
            if (map.key(element, argument)) {
                key = i;
            } else if (map.same(argument)) {
                owner = i;
            }
        }
        return key >= 0 && owner >= 0 && forwards(call, owner, key, 0);
    }

    public boolean forwards(MethodCallExpr call, int owner, int key, int depth) {
        if (depth >= 4) {
            return false;
        }
        if (graph == null) {
            graph = CallGraph.of(sources);
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.size() != 1) {
            return false;
        }
        MethodDeclaration method = targets.getFirst();
        BlockStmt body = method.getBody().orElse(null);
        if (method.getParameters().size() != call.getArguments().size() || body == null || body.getStatements().size() != 1
                || !(body.getStatement(0) instanceof ReturnStmt result)
                || !(result.getExpression().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr next)) {
            return false;
        }
        Parameter table = method.getParameter(owner);
        Parameter id = method.getParameter(key);
        if (read(next) && next.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == table
                && LocalTypes.findDeclaration(next.getArgument(0)).orElse(null) == id) {
            return true;
        }
        int nextOwner = position(next, table);
        int nextKey = position(next, id);
        return nextOwner >= 0 && nextKey >= 0 && forwards(next, nextOwner, nextKey, depth + 1);
    }

    public static int position(MethodCallExpr call, Parameter parameter) {
        for (int index = 0; index < call.getArguments().size(); index++) {
            if (LocalTypes.findDeclaration(call.getArgument(index)).orElse(null) == parameter) {
                return index;
            }
        }
        return -1;
    }
}
