package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Доказательство малой границы у набора тестовых случаев, собранного в локальной фабрике. */
public final class FixedTestInputs {
    private static final Set<String> MAPS = Set.of("HashMap", "LinkedHashMap", "TreeMap");
    private static final Set<String> COLLECTIONS = Set.of("ArrayList", "LinkedList", "HashSet", "LinkedHashSet");

    private FixedTestInputs() {
    }

    public static boolean smallIteration(Node iteration) {
        if (IterationBounds.isSmallIteration(iteration)) {
            return true;
        }
        if (iteration instanceof ForEachStmt loop) {
            return smallFactory(loop.getIterable());
        }
        return iteration instanceof LambdaExpr lambda
                && lambda.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getNameAsString().equals("forEach")
                && call.getScope().filter(FixedTestInputs::smallFactory).isPresent();
    }

    public static boolean smallFactory(Expression source) {
        return factory(source).filter(FixedTestInputs::fixedResult).isPresent();
    }

    private static Optional<BlockStmt> factory(Expression source) {
        if (!(Nodes.unwrap(source) instanceof MethodCallExpr call) || !call.getArguments().isEmpty()
                || call.getScope().filter(value -> !value.isThisExpr()).isPresent()
                || !(Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration test)
                || !(test.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return Optional.empty();
        }
        List<MethodDeclaration> factories = owner.getMethodsByName(call.getNameAsString()).stream()
                .filter(method -> method.getParameters().isEmpty()).toList();
        if (factories.size() != 1) {
            return Optional.empty();
        }
        MethodDeclaration factory = factories.getFirst();
        return (factory.isPrivate() || factory.isStatic() || factory.isFinal())
                ? factory.getBody() : Optional.empty();
    }

    /** Пустой результат означает, что фактический состав коллекции доказать не удалось. */
    public static List<Expression> elements(Expression source, boolean mapValues) {
        Expression value = Nodes.unwrap(source);
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("of")) {
            return literalElements(call, mapValues);
        }
        BlockStmt body = factory(value).filter(FixedTestInputs::fixedResult).orElse(null);
        if (body == null) {
            return List.of();
        }
        Expression result = body.findFirst(ReturnStmt.class).flatMap(ReturnStmt::getExpression).orElse(null);
        if (result instanceof MethodCallExpr call) {
            return literalElements(call, mapValues);
        }
        if (!(result instanceof NameExpr name)) {
            return List.of();
        }
        VariableDeclarator collection = LocalTypes.stableLocal(name).orElse(null);
        List<Expression> values = new ArrayList<>();
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (collection != null && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == collection
                    && call.getNameAsString().equals(mapValues ? "put" : "add")
                    && call.getArguments().size() == (mapValues ? 2 : 1)) {
                values.add(call.getArgument(mapValues ? 1 : 0));
            }
        }
        return values;
    }

    private static List<Expression> literalElements(MethodCallExpr call, boolean mapValues) {
        if (!call.getNameAsString().equals("of")) {
            return List.of();
        }
        if (!mapValues && (MethodCalls.isStaticCallOn(call, "java.util.List")
                || MethodCalls.isStaticCallOn(call, "java.util.Set"))) {
            return List.copyOf(call.getArguments());
        }
        if (!mapValues || !MethodCalls.isStaticCallOn(call, "java.util.Map") || call.getArguments().size() % 2 != 0) {
            return List.of();
        }
        List<Expression> values = new ArrayList<>();
        for (int i = 1; i < call.getArguments().size(); i += 2) {
            values.add(call.getArgument(i));
        }
        return values;
    }

    private static boolean fixedResult(BlockStmt body) {
        List<ReturnStmt> returns = body.findAll(ReturnStmt.class);
        if (returns.size() != 1 || returns.getFirst().getParentNode().orElse(null) != body) {
            return false;
        }
        Expression returned = returns.getFirst().getExpression().orElse(null);
        if (returned instanceof MethodCallExpr) {
            return IterationBounds.isSmallSource(returned);
        }
        if (!(returned instanceof NameExpr name)) {
            return false;
        }
        VariableDeclarator variable = LocalTypes.stableLocal(name).orElse(null);
        if (variable == null
                || !(variable.getInitializer().orElse(null) instanceof ObjectCreationExpr creation)
                || !creation.getArguments().isEmpty() || creation.getAnonymousClassBody().isPresent()) {
            return false;
        }
        String type = creation.getType().getNameAsString();
        if ((!MAPS.contains(type) && !COLLECTIONS.contains(type))
                || !LibraryTypes.isType(creation.getType(), "java.util." + type)) {
            return false;
        }
        String operation = MAPS.contains(type) ? "put" : "add";
        int count = 0;
        for (NameExpr use : body.findAll(NameExpr.class)) {
            if (use == name || !use.getNameAsString().equals(variable.getNameAsString())) {
                continue;
            }
            // Любой алиас, передача наружу или заполнение в цикле отменяют доказательство.
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != use || !call.getNameAsString().equals(operation)
                    || !(call.getParentNode().orElse(null) instanceof ExpressionStmt statement)
                    || statement.getParentNode().orElse(null) != body) {
                return false;
            }
            count++;
        }
        return IterationBounds.isSmallBound(count);
    }
}
