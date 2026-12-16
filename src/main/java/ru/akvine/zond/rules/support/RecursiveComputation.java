package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.List;
import java.util.Set;

/** Проверка прямой рекурсии без предположений о чистоте других циклов графа вызовов. */
public final class RecursiveComputation {
    private static final Set<String> NUMBERS = Set.of("Byte", "Short", "Integer", "Long", "Float", "Double");
    private static final Set<String> LIST_IMPLEMENTATIONS = Set.of(
            "java.util.ArrayList", "java.util.LinkedList", "java.util.concurrent.CopyOnWriteArrayList");
    private final CallGraph graph;
    private final SideEffects effects;

    public RecursiveComputation(CallGraph graph, SideEffects effects) {
        this.graph = graph;
        this.effects = effects;
    }

    public boolean discardedBranch(MethodCallExpr dropped, MethodDeclaration method) {
        if (method.getType().isVoidType() || method.isSynchronized()
                || !(method.isPrivate() || method.isStatic() || method.isFinal())
                || Nodes.enclosingCallable(dropped).orElse(null) != method
                || !isDirectCall(dropped, method)) {
            return false;
        }
        // Требуется второй путь, на котором значение такой же перегрузки действительно используется.
        boolean usesResult = graph.callsFrom(method).stream()
                .filter(edge -> edge.target() == method && edge.site() != dropped)
                .map(CallGraph.Call::site)
                .anyMatch(site -> site.getParentNode().filter(ExpressionStmt.class::isInstance).isEmpty()
                        && isDirectCall(site, method));
        return usesResult && effects.hasNoEffects(method, call ->
                isDirectCall(call, method) || comparesWithoutEffects(call));
    }

    public boolean isDirectCall(MethodCallExpr call, MethodDeclaration method) {
        if (!call.getNameAsString().equals(method.getNameAsString())
                || call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()
                || Nodes.isInNestedScope(call, method)) {
            return false;
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        return targets.size() == 1 && targets.getFirst() == method
                && (graph.isExact(call) || method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                && owner.getMethodsByName(method.getNameAsString()).size() == 1);
    }

    // Не считаем compare(...) чистым по имени. Проверяем закрытый список локально созданных компараторов.
    public boolean comparesWithoutEffects(MethodCallExpr call) {
        if (!call.getNameAsString().equals("compare") || call.getArguments().size() != 2
                || !(call.getScope().orElse(null) instanceof MethodCallExpr get)
                || !get.getNameAsString().equals("get") || get.getArguments().size() != 1) {
            return false;
        }
        Node declared = get.getScope().flatMap(LocalTypes::findDeclaration).orElse(null);
        if (!(declared instanceof VariableDeclarator list)
                || !(list.getParentNode().orElse(null) instanceof FieldDeclaration field) || !field.isPrivate()
                || !(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || !(list.getInitializer().orElse(null) instanceof ObjectCreationExpr init)
                || init.getAnonymousClassBody().isPresent() || !init.getArguments().isEmpty()
                || LIST_IMPLEMENTATIONS.stream().noneMatch(type -> LibraryTypes.isType(init.getType(), type))) {
            return false;
        }
        boolean populated = false;
        for (Expression reference : owner.findAll(Expression.class, expression -> references(expression, list))) {
            if (!(reference.getParentNode().orElse(null) instanceof MethodCallExpr use)
                    || use.getScope().orElse(null) != reference || use.getArguments().size() != 1) {
                return false;
            }
            if (use.getNameAsString().equals("get")) {
                continue;
            }
            if (!use.getNameAsString().equals("add") || !simpleComparator(use.getArgument(0))) {
                return false;
            }
            populated = true;
        }
        return populated;
    }

    public boolean references(Expression reference, VariableDeclarator list) {
        String name = list.getNameAsString();
        // Публичный метод владельца может также передать наружу список другого экземпляра.
        if (reference.isFieldAccessExpr()) {
            return reference.asFieldAccessExpr().getNameAsString().equals(name);
        }
        return reference.isNameExpr() && reference.asNameExpr().getNameAsString().equals(name)
                && LocalTypes.findDeclaration(reference).orElse(null) == list;
    }

    public boolean simpleComparator(Expression value) {
        if (!(value instanceof ObjectCreationExpr creation)
                || !LibraryTypes.isType(creation.getType(), "java.util.Comparator")
                || creation.getAnonymousClassBody().isEmpty()) {
            return false;
        }
        List<BodyDeclaration<?>> members = creation.getAnonymousClassBody().get();
        if (members.size() != 1 || !(members.getFirst() instanceof MethodDeclaration compare)
                || !compare.getNameAsString().equals("compare") || compare.isSynchronized()
                || compare.getParameters().size() != 2 || compare.getBody().isEmpty()
                || compare.getBody().get().getStatements().size() != 1
                || !(compare.getBody().get().getStatement(0) instanceof ReturnStmt)) {
            return false;
        }
        return effects.hasNoEffects(compare, this::numericComparison);
    }

    public boolean numericComparison(MethodCallExpr call) {
        if (!call.getNameAsString().equals("compare") || call.getArguments().size() != 2) {
            return false;
        }
        String owner = call.getScope().map(MethodCalls::receiverName).orElse("");
        return NUMBERS.contains(owner) && MethodCalls.isStaticCallOn(call, "java.lang." + owner);
    }
}
