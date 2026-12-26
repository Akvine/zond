package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

/** Проверяет фактический аргумент вызова локального помощника, который откатывает транзакцию. */
public final class JdbcRollbackCalls {
    private JdbcRollbackCalls() {
    }

    public static boolean delegates(MethodCallExpr call, Node owner, Node connection) {
        if (call.getArguments().isEmpty() || !(owner.getParentNode().orElse(null) instanceof TypeDeclaration<?> type)) {
            return false;
        }
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        if (scope != null && !scope.isThisExpr() && !(scope.isNameExpr()
                && scope.asNameExpr().getNameAsString().equals(type.getNameAsString())
                && LocalTypes.findDeclaration(scope).isEmpty())) {
            return false;
        }
        if (DeclaredMembers.of(type).methods(call.getNameAsString()).isEmpty()) {
            return false;
        }
        MethodDeclaration helper = MethodCalls.findCallee(call, type).orElse(null);
        if (helper == null || helper == owner || helper.getBody().isEmpty()
                || !(helper.isPrivate() || helper.isFinal() || helper.isStatic())) {
            return false;
        }
        for (int index = 0; index < Math.min(call.getArguments().size(), helper.getParameters().size()); index++) {
            Parameter parameter = helper.getParameter(index);
            if (!parameter.isVarArgs() && JdbcReceivers.origin(call.getArgument(index), owner) == connection
                    && rollsBack(helper, parameter)) {
                return true;
            }
        }
        return false;
    }

    public static boolean onNormalPath(MethodCallExpr operation, MethodDeclaration helper) {
        return !Branches.isGuardedOnNormalPath(operation, helper)
                && !ConstantValues.isUnreachable(operation, helper)
                && helper.findFirst(ReturnStmt.class, exit -> !Nodes.isInNestedScope(exit, helper)
                && exit.getBegin().flatMap(start -> operation.getBegin().map(start::isBefore)).orElse(false)
                && !ConstantValues.isUnreachable(exit, helper)).isEmpty();
    }

    private static boolean rollsBack(MethodDeclaration helper, Parameter parameter) {
        return helper.findFirst(MethodCallExpr.class, operation -> operation.getNameAsString().equals("rollback")
                && operation.getArguments().isEmpty() && !Nodes.isInNestedScope(operation, helper)
                && onNormalPath(operation, helper)
                && JdbcReceivers.receiver(operation, helper) == parameter).isPresent();
    }
}
