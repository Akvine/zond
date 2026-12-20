package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Связывает вызов функционального интерфейса с лямбдой, которую вернул метод-фабрика. */
public final class ReturnedCallbacks {
    private static final Map<String, Set<String>> INTERFACES = Map.of(
            "accept", Set.of("Consumer", "BiConsumer", "IntConsumer", "LongConsumer", "DoubleConsumer"),
            "apply", Set.of("Function", "BiFunction", "UnaryOperator", "BinaryOperator"),
            "get", Set.of("Supplier"), "run", Set.of("Runnable"),
            "call", Set.of("Callable"), "test", Set.of("Predicate", "BiPredicate"));

    private ReturnedCallbacks() {
    }

    public record Invocation(MethodDeclaration factory, LambdaExpr body) {
        public boolean excludes(Node site) {
            if (Nodes.enclosingCallable(site).orElse(null) == factory) {
                return !body.isAncestorOf(site) || CodeContexts.isDeferred(site, body);
            }
            return CodeContexts.isDeferred(site);
        }
    }

    public static boolean deferred(Node node, Node boundary) {
        for (Node owner = node.getParentNode().orElse(null); owner != null && owner != boundary
                && !(owner instanceof BodyDeclaration<?>); owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof LambdaExpr lambda && returned(lambda)) {
                return true;
            }
        }
        return false;
    }

    private static boolean returned(LambdaExpr lambda) {
        Node parent = lambda.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr || parent instanceof CastExpr || parent instanceof ConditionalExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        return parent instanceof ReturnStmt;
    }

    public static Optional<Invocation> invoked(MethodCallExpr call, CallGraph graph) {
        Set<String> types = INTERFACES.get(call.getNameAsString());
        if (types == null || call.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression scope = Nodes.unwrap(call.getScope().orElseThrow());
        if (scope.isNameExpr()) {
            scope = LocalTypes.stableLocal(scope).flatMap(VariableDeclarator::getInitializer)
                    .map(Nodes::unwrap).orElse(null);
        }
        if (!(scope instanceof MethodCallExpr factory) || graph.operations().simulated(factory)) {
            return Optional.empty();
        }
        List<MethodDeclaration> targets = graph.targetsOf(factory);
        if (targets.size() != 1) {
            return Optional.empty();
        }
        MethodDeclaration method = targets.getFirst();
        if (!types.contains(LocalTypes.typeName(method.getType())) || method.getBody().isEmpty()) {
            return Optional.empty();
        }
        List<ReturnStmt> returns = method.getBody().orElseThrow().findAll(ReturnStmt.class, statement ->
                Nodes.enclosingCallable(statement).orElse(null) == method && !insideLambda(statement, method));
        if (returns.size() != 1) {
            return Optional.empty();
        }
        Expression expression = returns.getFirst().getExpression().map(Nodes::unwrap).orElse(null);
        if (expression instanceof CastExpr cast) {
            expression = Nodes.unwrap(cast.getExpression());
        }
        if (expression instanceof LambdaExpr lambda && lambda.getParameters().size() == call.getArguments().size()) {
            return Optional.of(new Invocation(method, lambda));
        }
        return Optional.empty();
    }

    private static boolean insideLambda(Node site, MethodDeclaration method) {
        for (Node owner = site.getParentNode().orElse(null); owner != null && owner != method;
             owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof LambdaExpr) {
                return true;
            }
        }
        return false;
    }
}
