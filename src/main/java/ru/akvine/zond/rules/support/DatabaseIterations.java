package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.WhileStmt;

import java.util.Set;

/** Выполнение команды на каждый элемент отличается от обработки пачки и от регистрации обработчика. */
public final class DatabaseIterations {
    private static final Set<String> BATCH = Set.of("executeBatch", "executeLargeBatch", "batchUpdate");
    private static final Set<String> GAUGES = Set.of("Gauge", "TimeGauge", "FunctionCounter", "FunctionTimer");

    private DatabaseIterations() {
    }

    public static boolean repeatedSql(MethodCallExpr call, OperationIndex operations) {
        return !BATCH.contains(call.getNameAsString()) && operations.executesSql(call);
    }

    // Сравнение нескольких вариантов в параметризованной проверке не масштабируется с объёмом данных.
    public static boolean fixedTestCases(Node operation) {
        if (!ExecutionSources.test(operation) || !(Nodes.enclosingCallable(operation).orElse(null)
                instanceof MethodDeclaration test) || !TestClasses.isTestMethod(test)) {
            return false;
        }
        if (operation instanceof MethodReferenceExpr reference) {
            return MethodReferences.perElementOperation(reference)
                    .filter(call -> !CodeContexts.isRepeatedOverData(call))
                    .flatMap(MethodCallExpr::getScope)
                    .filter(source -> IterationBounds.isSmallSource(source) || FixedTestInputs.smallFactory(source))
                    .isPresent();
        }
        return Loops.enclosingIteration(operation).filter(FixedTestInputs::smallIteration)
                .filter(iteration -> !CodeContexts.isRepeatedOverData(iteration)).isPresent();
    }

    public static boolean insideTestAssertion(MethodCallExpr call) {
        return ExecutionSources.test(call) && call.findAncestor(MethodCallExpr.class)
                .map(MethodCallExpr::getNameAsString).filter(name -> name.startsWith("assert")).isPresent();
    }

    public static boolean excluded(Node node) {
        if (CodeContexts.isInScheduledTask(node) || ReturnedCallbacks.deferred(node, null)) {
            return true;
        }
        for (Node owner = node; owner != null && !(owner instanceof MethodDeclaration);
             owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof LambdaExpr lambda && registeredGauge(lambda)) {
                return true;
            }
        }
        return Loops.enclosingIteration(node).filter(ForStmt.class::isInstance)
                .map(ForStmt.class::cast).filter(DatabaseIterations::partitioned).isPresent();
    }

    private static boolean registeredGauge(LambdaExpr lambda) {
        if (!(lambda.getParentNode().orElse(null) instanceof MethodCallExpr call)) {
            return false;
        }
        return call.getNameAsString().equals("builder") && call.getScope().map(MethodCalls::receiverName)
                .filter(GAUGES::contains).isPresent();
    }

    // for (int first = 0; first < size; first += step) { ... subList(first, min(first + step, size)) ... }
    public static boolean partitioned(ForStmt loop) {
        for (Expression update : loop.getUpdate()) {
            if (!(update instanceof AssignExpr step) || step.getOperator() != AssignExpr.Operator.PLUS
                    || !step.getTarget().isNameExpr() || Long.valueOf(1).equals(ConstantOperations.number(step.getValue()))) {
                continue;
            }
            String counter = step.getTarget().asNameExpr().getNameAsString();
            if (loop.getBody().findFirst(MethodCallExpr.class, call -> call.getNameAsString().equals("subList")
                    && call.getArguments().size() == 2 && call.getArgument(0).isNameExpr()
                    && call.getArgument(0).asNameExpr().getNameAsString().equals(counter)
                    && call.getArgument(1).findFirst(BinaryExpr.class, addition ->
                            addition.getOperator() == BinaryExpr.Operator.PLUS
                            && addition.getLeft().equals(step.getTarget())
                            && addition.getRight().equals(step.getValue())).isPresent()).isPresent()) {
                return true;
            }
        }
        return false;
    }

    public static boolean batchCursor(MethodCallExpr call, CallGraph graph) {
        String name = call.getNameAsString();
        if ((!name.equals("hasNext") && !name.equals("next")) || call.getScope().isEmpty()) {
            return false;
        }
        if (!(Nodes.enclosingLoop(call).orElse(null) instanceof WhileStmt loop)
                || loop.getCondition().findFirst(MethodCallExpr.class, condition ->
                condition.getNameAsString().equals("hasNext") && condition.getScope().equals(call.getScope())).isEmpty()) {
            return false;
        }
        for (MethodDeclaration target : graph.targetsOf(call)) {
            if (target.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                    && owner.getMethodsByName("next").stream().anyMatch(method ->
                    method.getParameters().isEmpty() && Set.of("List", "Collection", "Set")
                            .contains(LocalTypes.typeName(method.getType())))) {
                return true;
            }
        }
        return false;
    }
}
