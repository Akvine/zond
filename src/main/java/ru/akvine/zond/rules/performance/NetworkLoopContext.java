package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.DatabaseIterations;
import ru.akvine.zond.rules.support.DatabasePartitions;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class NetworkLoopContext {
    private NetworkLoopContext() {
    }

    /** Проверяем именно переданный срез. Соседние запросы в том же цикле могут быть поэлементными. */
    public static boolean batch(MethodCallExpr call) {
        if (DatabasePartitions.consumesBatch(call)) {
            return true;
        }
        if (!(Loops.enclosingIteration(call).orElse(null) instanceof ForStmt loop)
                || !DatabaseIterations.partitioned(loop) || CodeContexts.isRepeatedOverData(loop)) {
            return false;
        }
        return call.getArguments().stream().map(Nodes::unwrap).anyMatch(argument -> slice(argument, loop));
    }

    private static boolean slice(Expression argument, ForStmt loop) {
        Expression value = argument;
        if (argument.isNameExpr()) {
            value = LocalTypes.stableLocal(argument).filter(variable -> Nodes.isInside(variable, loop))
                    .flatMap(VariableDeclarator::getInitializer).orElse(null);
        }
        return value instanceof MethodCallExpr part && part.getNameAsString().equals("subList")
                && part.getArguments().size() == 2 && loop.getUpdate().stream()
                .filter(Expression::isAssignExpr).map(Expression::asAssignExpr)
                .anyMatch(step -> step.getTarget().equals(part.getArgument(0))
                        && part.getArgument(1).findFirst(Expression.class, step.getValue()::equals).isPresent());
    }

    public static boolean storedTask(MethodCallExpr call, CallGraph graph) {
        Node iteration = Loops.enclosingIteration(call).orElse(null);
        for (Node scope = call; scope != null && scope != iteration; scope = scope.getParentNode().orElse(null)) {
            if (scope instanceof LambdaExpr lambda && lambda.getParentNode().orElse(null) instanceof VariableDeclarator task
                    && Set.of("Callable", "Runnable").contains(LocalTypes.typeName(task.getType()))) {
                return !CodeContexts.isDeferred(call) && iteration != null && iteration.findFirst(NameExpr.class,
                        use -> task.getNameAsString().equals(use.getNameAsString())
                                && LocalTypes.findDeclaration(use).orElse(null) == task
                                && !stores(use, graph)).isEmpty();
            }
        }
        return false;
    }

    private static boolean stores(NameExpr use, CallGraph graph) {
        if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)) {
            return false;
        }
        int index = call.getArguments().indexOf(use);
        if (index < 0) {
            return false;
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.isEmpty()) {
            return collectionWrite(call);
        }
        if (targets.size() != 1) {
            return false;
        }
        MethodDeclaration method = targets.getFirst();
        if (method.getBody().isEmpty() || method.getParameters().size() <= index
                || method.getBody().get().getStatements().size() != 1
                || !(method.getBody().get().getStatement(0) instanceof ExpressionStmt statement)
                || !(statement.getExpression() instanceof MethodCallExpr write) || !collectionWrite(write)) {
            return false;
        }
        Parameter task = method.getParameter(index);
        return write.getArguments().stream().anyMatch(arg -> LocalTypes.findDeclaration(arg).orElse(null) == task)
                && write.findAll(NameExpr.class, arg -> LocalTypes.findDeclaration(arg).orElse(null) == task).size() == 1;
    }

    private static boolean collectionWrite(MethodCallExpr call) {
        return call.getScope().isPresent() && (call.getNameAsString().equals("add") && call.getArguments().size() == 1
                || call.getNameAsString().equals("put") && call.getArguments().size() == 2);
    }

    public static boolean parallelTask(MethodCallExpr call) {
        if (CodeContexts.isDeferred(call)) {
            return true;
        }
        LambdaExpr callback = call.findAncestor(LambdaExpr.class).orElse(null);
        return callback != null && callback.getParentNode().orElse(null) instanceof MethodCallExpr submit
                && Set.of("runAsync", "supplyAsync", "submit").contains(submit.getNameAsString());
    }

    public static boolean simulated(MethodCallExpr call, LoopOperation operation, CallGraph graph) {
        if (!ExecutionSources.test(call) || !(Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration test)
                || !TestClasses.isTestMethod(test) || IterationBounds.repetitionBound(call).orElse(Long.MAX_VALUE) > 10
                || operation.chain().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        Expression client = call.getScope().get();
        if (!(test.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)) {
            return false;
        }
        return LocalTypes.stableLocal(client).flatMap(VariableDeclarator::getInitializer)
                .filter(MethodCallExpr.class::isInstance).map(MethodCallExpr.class::cast)
                .filter(factory -> forwardsArgument(factory, type))
                .stream().flatMap(factory -> factory.getArguments().stream()).filter(Expression::isMethodCallExpr)
                .map(Expression::asMethodCallExpr).map(argument -> MethodCalls.findCallee(argument, type))
                .flatMap(Optional::stream).filter(MethodDeclaration::isPrivate)
                .flatMap(factory -> factory.getBody().stream())
                .filter(body -> body.getStatements().size() == 1 && body.getStatement(0).isReturnStmt())
                .flatMap(body -> body.getStatement(0).asReturnStmt().getExpression().stream())
                .filter(Expression::isObjectCreationExpr).map(Expression::asObjectCreationExpr)
                .filter(stub -> stub.getAnonymousClassBody().isPresent())
                .flatMap(stub -> stub.findAll(MethodDeclaration.class).stream())
                .anyMatch(method -> operation.chain().get().path().contains(method.getNameAsString())
                        && graph.operations().sitesOf(method).stream().noneMatch(site -> graph.operations().network(site).isPresent())
                        && method.findFirst(ThrowStmt.class).isPresent());
    }

    /** Заглушка действует только для транспорта, к которому привязан сервер, и только после build(). */
    public static boolean mockedTransport(MethodCallExpr call, MethodDeclaration target, Node site) {
        if (!(site instanceof MethodCallExpr network) || network.getScope().isEmpty()
                || Nodes.enclosingCallable(network).orElse(null) != target || call.getScope().isEmpty()
                || !ExecutionSources.test(call) || !(Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration test)
                || !TestClasses.isTestMethod(test) || IterationBounds.repetitionBound(call).orElse(Long.MAX_VALUE) > 10
                || call.findAncestor(MethodCallExpr.class).filter(outer -> outer.getNameAsString().startsWith("assert")).isEmpty()) {
            return false;
        }
        Expression client = call.getScope().get();
        String field = MethodCalls.receiverName(network.getScope().get());
        return test.findFirst(MethodCallExpr.class, mock -> bindsServer(mock, client, field, call)).isPresent();
    }

    private static boolean bindsServer(MethodCallExpr mock, Expression client, String field, MethodCallExpr call) {
        if (!mock.getNameAsString().equals("bindTo") || mock.getScope().map(Object::toString)
                .filter("MockRestServiceServer"::equals).isEmpty() || mock.getArguments().size() != 1
                || !(mock.getParentNode().orElse(null) instanceof MethodCallExpr build)
                || !build.getNameAsString().equals("build") || !build.getArguments().isEmpty()
                || mock.getEnd().isEmpty() || call.getBegin().isEmpty()
                || !mock.getEnd().get().isBefore(call.getBegin().get())) {
            return false;
        }
        Expression value = Nodes.unwrap(mock.getArgument(0));
        if (value.isCastExpr()) {
            value = Nodes.unwrap(value.asCastExpr().getExpression());
        }
        return value instanceof MethodCallExpr read && read.getNameAsString().equals("getField")
                && read.getScope().map(Object::toString).filter("ReflectionTestUtils"::equals).isPresent()
                && read.getArguments().size() == 2 && read.getArgument(0).equals(client)
                && LocalTypes.findDeclaration(client).isPresent()
                && LocalTypes.findDeclaration(read.getArgument(0)).orElse(null) == LocalTypes.findDeclaration(client).orElse(null)
                && read.getArgument(1).isStringLiteralExpr() && read.getArgument(1).asStringLiteralExpr().asString().equals(field)
                && build.findAncestor(ExpressionStmt.class).flatMap(Node::getParentNode)
                .filter(parent -> parent instanceof BlockStmt && parent.isAncestorOf(call)).isPresent();
    }

    private static boolean forwardsArgument(MethodCallExpr call, ClassOrInterfaceDeclaration type) {
        MethodDeclaration factory = MethodCalls.findCallee(call, type).orElse(null);
        if (factory == null || !factory.isPrivate() || call.getArguments().size() != 1
                || factory.getParameters().size() != 1 || factory.getBody().isEmpty()
                || factory.getBody().get().getStatements().size() != 1
                || !(factory.getBody().get().getStatement(0) instanceof ReturnStmt result)
                || !(result.getExpression().orElse(null) instanceof ObjectCreationExpr object)
                || object.getAnonymousClassBody().isPresent()) {
            return false;
        }
        Parameter expected = factory.getParameter(0);
        for (Expression argument : object.getArguments()) {
            if (argument instanceof MethodCallExpr list && list.getNameAsString().equals("of")
                    && list.getScope().map(Object::toString).filter("List"::equals).isPresent()
                    && list.getArguments().size() == 1) {
                argument = list.getArgument(0);
            }
            if (LocalTypes.findDeclaration(argument).orElse(null) == expected) {
                return true;
            }
        }
        return false;
    }
}
