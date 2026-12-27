package ru.akvine.zond.rules.support.mongo;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Изменения через локальные ссылки до передачи документа в драйвер. */
public final class MongoWrites {
    private static final int MAX_WRITES = 128;
    private static final Set<String> READ_ONLY = Set.of("get", "getString", "getInteger", "getBoolean",
            "getDouble", "getLong", "toJson", "toString", "containsKey", "isEmpty", "size");

    private MongoWrites() {
    }

    public static YamlNode apply(Expression target, MethodCallExpr site, YamlNode initial,
                                 MongoExpressions values, int depth) {
        Node root = LocalTypes.aliasRoot(target).orElse(null);
        if (!(root instanceof VariableDeclarator variable) || site.getBegin().isEmpty()) {
            return YamlNode.missing();
        }
        BlockStmt block = variable.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || !Nodes.isInside(site, block)) {
            return YamlNode.missing();
        }
        int remaining = MAX_WRITES;
        YamlNode result = initial;
        for (NameExpr use : block.findAll(NameExpr.class)) {
            if (use.getBegin().isEmpty() || !use.getBegin().get().isBefore(site.getBegin().get())
                    || LocalTypes.aliasRoot(use).orElse(null) != root) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias && !ConstantValues.isReassigned(alias)) {
                continue;
            }
            if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != use) {
                return YamlNode.missing();
            }
            if (READ_ONLY.contains(call.getNameAsString())) {
                continue;
            }
            Node outer = Nodes.outerCall(call);
            if (!(outer.getParentNode().orElse(null) instanceof ExpressionStmt statement)
                    || statement.getParentNode().orElse(null) != block) {
                return YamlNode.missing();
            }
            MethodCallExpr change = call;
            while (true) {
                if (--remaining < 0 || !MongoExpressions.mutator(change.getNameAsString())) {
                    return YamlNode.missing();
                }
                result = values.apply(change, result, depth);
                if (change == outer || !result.exists()) {
                    break;
                }
                change = (MethodCallExpr) change.getParentNode().orElseThrow();
            }
            if (!result.exists()) {
                return result;
            }
        }
        return result;
    }
}
