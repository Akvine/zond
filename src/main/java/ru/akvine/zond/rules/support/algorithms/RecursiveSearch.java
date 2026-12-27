package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** Рекурсивный вызов с теми же данными должен уменьшать интервал до достижения базового случая. */
public final class RecursiveSearch {
    private RecursiveSearch() {
    }

    public static void analyze(SourceFile source, List<Bisections.Issue> found) {
        for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
            if (method.getBody().isEmpty() || method.getParameters().size() < 2) {
                continue;
            }
            List<Statement> steps = method.getBody().get().getStatements();
            if (steps.size() < 3 || !(steps.getFirst() instanceof IfStmt base)
                    || base.getElseStmt().isPresent() || !exits(base.getThenStmt())) {
                continue;
            }
            Midpoints.Bounds bounds = Midpoints.bounds(base.getCondition(), false);
            if (bounds == null || !(bounds.low() instanceof Parameter) || !(bounds.high() instanceof Parameter)) {
                continue;
            }
            for (Statement step : steps) {
                if (step.isExpressionStmt() && step.asExpressionStmt().getExpression() instanceof VariableDeclarationExpr decl) {
                    for (VariableDeclarator local : decl.getVariables()) {
                        Midpoints.Formula midpoint = Midpoints.of(local, bounds);
                        if (midpoint != null) {
                            calls(method, bounds, midpoint, found);
                        }
                    }
                }
            }
        }
    }

    private static boolean exits(Statement step) {
        if (step instanceof BlockStmt block && block.getStatements().size() == 1) {
            step = block.getStatement(0);
        }
        return step.isReturnStmt() || step.isThrowStmt();
    }

    private static void calls(MethodDeclaration method, Midpoints.Bounds bounds, Midpoints.Formula midpoint,
                              List<Bisections.Issue> found) {
        if (!(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return;
        }
        boolean seen = false;
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (!method.getNameAsString().equals(call.getNameAsString())
                    || call.getArguments().size() != method.getParameters().size()
                    || call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()
                    || Nodes.isInNestedScope(call, method) || MethodCalls.findCallee(call, owner).orElse(null) != method) {
                continue;
            }
            if (!seen && call.findFirst(NameExpr.class, midpoint::isPosition).isPresent()) {
                seen = true;
                if (midpoint.signedSum()) {
                    found.add(Bisections.overflow(midpoint));
                }
            }
            if (sameInputs(method, call, bounds, midpoint)) {
                found.add(new Bisections.Issue(Bisections.Kind.PROGRESS, call,
                        "Рекурсивный вызов может получить те же аргументы. Для соседних границ проверьте "
                                + "округление середины и исключение уже проверенной позиции."));
                return;
            }
        }
    }

    private static boolean sameInputs(MethodDeclaration method, MethodCallExpr call, Midpoints.Bounds bounds,
                                      Midpoints.Formula midpoint) {
        boolean reused = false;
        for (int i = 0; i < method.getParameters().size(); i++) {
            Parameter expected = method.getParameter(i);
            Expression argument = call.getArgument(i);
            if (LocalTypes.findDeclaration(argument).orElse(null) == expected) {
                continue;
            }
            if (midpoint.isPosition(argument) && (expected == bounds.low() && (bounds.inclusive() || !midpoint.upper())
                    || expected == bounds.high() && (bounds.inclusive() || midpoint.upper()))) {
                reused = true;
            } else {
                return false;
            }
        }
        return reused;
    }
}
