package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.models.SourceFile;

import java.util.List;
import java.util.Set;

public final class AttemptResults {
    public enum Contract {
        NO_FAILURE_RESULT, DEPENDS_ON_IMPLEMENTATION, MAY_FAIL
    }

    private AttemptResults() {
    }

    public static Contract contract(List<SourceFile> files, MethodCallExpr call) {
        CallGraph graph = CallGraph.of(files);
        if (!graph.isExact(call) && !declaredReceiver(files, graph, call)) {
            return Contract.MAY_FAIL;
        }
        if (graph.declarationOf(call).filter(method -> method.getType().isVoidType()).isPresent()) {
            return Contract.NO_FAILURE_RESULT;
        }
        List<MethodDeclaration> targets = graph.targetsOf(call).stream()
                .filter(method -> method.getBody().isPresent()).toList();
        if (targets.isEmpty() || targets.stream().noneMatch(AttemptResults::alwaysTrue)) {
            return Contract.MAY_FAIL;
        }
        if (targets.stream().allMatch(AttemptResults::alwaysTrue)
                && (graph.isInjected(call) || targets.stream().allMatch(AttemptResults::fixedTarget))) {
            return Contract.NO_FAILURE_RESULT;
        }
        return Contract.DEPENDS_ON_IMPLEMENTATION;
    }

    private static boolean declaredReceiver(List<SourceFile> files, CallGraph graph, MethodCallExpr call) {
        MethodDeclaration method = graph.declarationOf(call).orElse(null);
        if (method == null) {
            return false;
        }
        return call.getScope().flatMap(LibraryTypes::declared)
                .filter(type -> type.isClassOrInterfaceType())
                .flatMap(type -> ProjectClasses.of(files).resolve(type.asClassOrInterfaceType()))
                .filter(owner -> method.getParentNode().orElse(null) == owner)
                .filter(owner -> owner.getMethodsByName(method.getNameAsString()).stream()
                        .filter(candidate -> MethodCalls.matches(candidate, call)).count() == 1)
                .isPresent();
    }

    private static boolean fixedTarget(MethodDeclaration target) {
        return target.isFinal() || target.isStatic() || target.isPrivate()
                || target.getParentNode().filter(parent -> parent instanceof ClassOrInterfaceDeclaration owner
                && owner.isFinal()).isPresent();
    }

    private static boolean alwaysTrue(MethodDeclaration target) {
        if (!Set.of("boolean", "Boolean").contains(LocalTypes.typeName(target.getType()))) {
            return false;
        }
        List<ReturnStmt> returns = target.findAll(ReturnStmt.class, statement -> !Nodes.isInNestedScope(statement, target));
        return !returns.isEmpty() && returns.stream().allMatch(statement -> statement.getExpression().map(Nodes::unwrap)
                .filter(value -> value.isBooleanLiteralExpr() && value.asBooleanLiteralExpr().getValue()).isPresent());
    }

    public static boolean verifiesDelegation(MethodCallExpr call) {
        if (call.getArguments().stream().noneMatch(AttemptResults::emptyTask)
                || !(Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration method)
                || !TestClasses.isTestMethod(method)
                || !(call.getParentNode().orElse(null) instanceof Statement attempt)
                || !(attempt.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        for (int index = 0; index + 1 < block.getStatements().size(); index++) {
            if (block.getStatement(index) == attempt) {
                Statement next = block.getStatement(index + 1);
                return next.isExpressionStmt() && next.asExpressionStmt().getExpression() instanceof MethodCallExpr verify
                        && verify.getNameAsString().equals(call.getNameAsString()) && TestDoubles.verification(verify);
            }
        }
        return false;
    }

    private static boolean emptyTask(Expression expression) {
        return expression instanceof LambdaExpr lambda && lambda.getBody() instanceof BlockStmt body
                && body.getStatements().isEmpty();
    }
}
