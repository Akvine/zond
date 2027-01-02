package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** Метод JDBC принимает произвольный SQL и явно передаёт вызывающему и результат, и исключение. */
public final class SingleRowDelegates {
    private SingleRowDelegates() {
    }

    public static boolean forwards(MethodCallExpr call, MethodDeclaration method) {
        if (!call.getNameAsString().equals("queryForObject") || call.getArguments().isEmpty()
                || method.getThrownExceptions().stream().map(LocalTypes::typeName)
                .noneMatch(name -> name.equals("DataAccessException") || name.equals("IncorrectResultSizeDataAccessException"))) {
            return false;
        }
        Expression sql = Nodes.unwrap(call.getArgument(0));
        if (!(sql instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter)
                || parameter.getParentNode().orElse(null) != method || ConstantValues.isReassigned(parameter)
                || !LocalTypes.typeName(parameter.getType()).equals("String")) {
            return false;
        }
        Node parent = call.getParentNode().orElse(null);
        if (parent instanceof ReturnStmt) {
            return true;
        }
        if (parent instanceof VariableDeclarator local && local.getInitializer().orElse(null) == call) {
            return !ConstantValues.isReassigned(local) && returns(method, local);
        }
        if (!(parent instanceof MethodCallExpr wrapper) || wrapper.getArguments().size() != 1
                || wrapper.getArgument(0) != call || !(wrapper.getParentNode().orElse(null) instanceof ReturnStmt)) {
            return false;
        }
        if (wrapper.getScope().isPresent()) {
            return wrapper.getNameAsString().equals("requireNonNull") && wrapper.getScope().get() instanceof NameExpr receiver
                    && receiver.getNameAsString().equals("Objects") && LocalTypes.findDeclaration(receiver).isEmpty();
        }
        TypeDeclaration<?> owner = method.findAncestor(TypeDeclaration.class).orElse(null);
        MethodDeclaration delegate = owner == null ? null : MethodCalls.findCallee(wrapper, owner).orElse(null);
        return delegate != null && delegate.isPrivate() && delegate.getParameters().size() == 1
                && !ConstantValues.isReassigned(delegate.getParameter(0)) && returns(delegate, delegate.getParameter(0));
    }

    private static boolean returns(MethodDeclaration method, Node source) {
        List<ReturnStmt> results = method.findAll(ReturnStmt.class, statement -> !Nodes.isInNestedScope(statement, method));
        return results.size() == 1 && results.getFirst().getExpression().flatMap(LocalTypes::findDeclaration)
                .orElse(null) == source;
    }
}
