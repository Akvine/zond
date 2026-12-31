package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SpringDataTypes;

import java.util.List;
import java.util.Set;

/** Выбор одного объекта из заранее полученного списка перед persist новой сущности. */
public final class LoadedEntitySelection {
    private static final Set<String> STAGES = Set.of("stream", "parallelStream", "filter", "sorted", "distinct",
            "limit", "skip", "findFirst", "findAny", "orElseThrow", "get", "getFirst", "getLast");

    private LoadedEntitySelection() {
    }

    public static boolean loaded(Expression linked, MethodCallExpr setter, CallGraph graph) {
        Expression value = LocalTypes.initialExpression(linked);
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        Expression direct = collectionOf(call);
        if (direct != null && loadedBefore(direct, setter)) {
            return true;
        }
        if (call.getArguments().isEmpty()) {
            return false;
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.size() != 1 || targets.getFirst().getBody().isEmpty()) {
            return false;
        }
        MethodDeclaration method = targets.getFirst();
        List<ReturnStmt> returns = method.findAll(ReturnStmt.class, statement -> !Nodes.isInNestedScope(statement, method));
        if (returns.isEmpty()) {
            return false;
        }
        for (ReturnStmt exit : returns) {
            Expression source = exit.getExpression().map(LoadedEntitySelection::collectionOf).orElse(null);
            if (source == null || !(LocalTypes.aliasRoot(source).orElse(null) instanceof Parameter parameter)
                    || parameter.getParentNode().orElse(null) != method || !readOnly(parameter)) {
                return false;
            }
            int position = method.getParameters().indexOf(parameter);
            if (position < 0 || position >= call.getArguments().size()
                    || !loadedBefore(call.getArgument(position), setter)) {
                return false;
            }
        }
        return true;
    }

    public static Expression collectionOf(Expression expression) {
        Expression current = LocalTypes.initialExpression(expression);
        Node declaration = LocalTypes.findDeclaration(current).orElse(null);
        if (declaration instanceof VariableDeclarator variable
                && variable.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ForEachStmt loop) {
            return loop.getIterable();
        }
        if (!(current instanceof MethodCallExpr getter)
                || !Evidence.named(getter, "get", "getFirst", "getLast", "orElseThrow")) {
            return null;
        }
        for (int step = 0; step < 12 && current instanceof MethodCallExpr call && call.getScope().isPresent()
                && STAGES.contains(call.getNameAsString()); step++) {
            current = call.getScope().get();
        }
        return current;
    }

    public static boolean loadedBefore(Expression input, MethodCallExpr setter) {
        Expression source = LocalTypes.initialExpression(input);
        if (!(source instanceof MethodCallExpr read) || !read.getNameAsString().startsWith("find")
                || read.getScope().filter(SpringDataTypes::receiver).isEmpty()
                || Loops.enclosingIteration(setter).filter(loop -> !Nodes.isInside(read, loop)).isEmpty()) {
            return false;
        }
        VariableDeclarator local = LocalTypes.stableLocal(input).orElse(null);
        if (local == null || local.getInitializer().orElse(null) != read) {
            return false;
        }
        return Nodes.localBindingScope(local).filter(scope ->
                scope.findFirst(NameExpr.class, name -> name != input && identifies(name, local, local.getNameAsString())
                        && !readOnlyUse(name)).isEmpty()).isPresent();
    }

    public static boolean readOnly(Parameter parameter) {
        return parameter.getParentNode().filter(scope -> scope.findFirst(NameExpr.class,
                name -> identifies(name, parameter, parameter.getNameAsString()) && !readOnlyUse(name)).isEmpty()).isPresent();
    }

    public static boolean identifies(NameExpr name, Node binding, String label) {
        return name.getNameAsString().equals(label) && LocalTypes.findDeclaration(name).orElse(null) == binding;
    }

    public static boolean readOnlyUse(NameExpr name) {
        Node parent = name.getParentNode().orElse(null);
        return parent instanceof ForEachStmt loop && loop.getIterable() == name
                || parent instanceof MethodCallExpr call && call.getScope().orElse(null) == name
                && Evidence.named(call, "get", "getFirst", "getLast", "size", "isEmpty", "stream", "parallelStream");
    }
}
