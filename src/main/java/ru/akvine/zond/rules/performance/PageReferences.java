package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DataCallbacks;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Только потребители именно этой версии страницы. Присваивание другой страницы разрывает связь. */
public final class PageReferences {
    private static final int MAX_USES = 64;

    private PageReferences() {
    }

    public static List<Expression> reads(Node declaration, Node write) {
        Node scope = declaration.getParentNode().orElse(null) instanceof LambdaExpr lambda
                ? lambda : Nodes.enclosingCallable(declaration).orElse(null);
        String name = declaration instanceof Parameter parameter ? parameter.getNameAsString()
                : declaration instanceof VariableDeclarator local ? local.getNameAsString() : "";
        if (scope == null || name.isEmpty()) {
            return null;
        }
        ReachingDefinitions definitions = ConstantValues.isReassigned(declaration)
                ? ReachingDefinitions.forValueReads(scope) : null;
        List<Expression> uses = new ArrayList<>();
        for (NameExpr use : scope.findAll(NameExpr.class)) {
            if (uses.size() >= MAX_USES) {
                return null;
            }
            if (!use.getNameAsString().equals(name) || LocalTypes.findDeclaration(use).orElse(null) != declaration
                    || use.getParentNode().orElse(null) instanceof AssignExpr assignment && assignment.getTarget() == use) {
                continue;
            }
            if (reached(definitions, write, use) && active(use, scope)) {
                uses.add(use);
            }
        }
        // JavaParser может представить локальное имя слева от :: как TypeExpr.
        for (MethodReferenceExpr reference : scope.findAll(MethodReferenceExpr.class)) {
            if (reference.getScope().isTypeExpr() && MethodReferences.receiverName(reference).equals(name)
                    && LocalTypes.findDeclaration(reference, name).orElse(null) == declaration
                    && reached(definitions, write, reference) && active(reference, scope)) {
                uses.add(reference);
            }
        }
        return uses;
    }

    public static boolean reached(ReachingDefinitions definitions, Node write, Expression read) {
        if (definitions == null) {
            return true;
        }
        Collection<Node> sources = definitions.definitionsAt(read).orElse(null);
        return sources == null || sources.stream().anyMatch(source -> source == write);
    }

    public static boolean active(Expression use, Node scope) {
        if (ConstantValues.isUnreachable(use, scope) || LazyPipeline.insideDormantCallback(use)) {
            return false;
        }
        for (Node node = use; node != null && node != scope; node = node.getParentNode().orElse(null)) {
            if ((node instanceof LambdaExpr || node instanceof MethodReferenceExpr)
                    && LazyPipeline.unconsumed((Expression) node, false, 12)
                    && DataCallbacks.applications((Expression) node, 0).isEmpty()) {
                return false;
            }
        }
        return true;
    }
}
