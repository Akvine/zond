package ru.akvine.zond.rules.support.identifiers;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Для локального индекса учитываем все записи, включая записи через псевдоним. */
public final class IdentifierWrites {
    private static final Set<String> READS = Set.of("contains", "get", "getOrDefault", "containsKey", "isEmpty",
            "size", "indexOf", "lastIndexOf", "containsValue", "hashCode", "equals");

    private IdentifierWrites() {
    }

    public static IdentifierProjection before(VariableDeclarator local, Expression query,
                                              boolean map, IdentifierMembers members) {
        Expression initial = local.getInitializer().map(Nodes::unwrap).orElse(null);
        Node scope = Nodes.enclosingCallable(local).orElse(null);
        if (initial == null || scope == null || !Nodes.isInside(query, scope)) {
            return null;
        }
        IdentifierProjection result = IdentifierProjection.of(initial, map, members);
        if (result == null && !(initial instanceof ObjectCreationExpr empty && empty.getArguments().isEmpty()
                && IdentifierProjection.container(empty, map))) {
            return null;
        }
        for (NameExpr use : scope.findAll(NameExpr.class)) {
            if (!Evidence.between(local, use, query) || LocalTypes.aliasRoot(use).orElse(null) != local) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias && !ConstantValues.isReassigned(alias)) {
                continue;
            }
            if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != use) {
                return null;
            }
            String name = call.getNameAsString();
            if (READS.contains(name) || ConstantValues.isUnreachable(call, scope)) {
                continue;
            }
            boolean append = map ? (name.equals("put") || name.equals("putIfAbsent")) && call.getArguments().size() == 2
                    : name.equals("add") && call.getArguments().size() == 1;
            if (!append) {
                return null;
            }
            IdentifierProjection write = IdentifierProjection.fromValue(call.getArgument(0), members);
            if (write == null || result != null && (result.owner() != write.owner() || !result.name().equals(write.name()))) {
                return null;
            }
            result = write;
        }
        return result;
    }
}
