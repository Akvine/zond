package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import java.util.Optional;

/** Связывает doBegin и doRollback по объекту транзакции и одному ConnectionHolder. */
public final class SpringTransactionCallbacks {
    private static final String MANAGER = "org.springframework.transaction.support.AbstractPlatformTransactionManager";
    private static final String DEFINITION = "org.springframework.transaction.TransactionDefinition";
    private static final String STATUS = "org.springframework.transaction.support.DefaultTransactionStatus";

    private SpringTransactionCallbacks() {
    }

    public static boolean rollsBack(Node owner, Node connection) {
        if (!(owner instanceof MethodDeclaration begin) || !callback(begin, "doBegin", 2)
                || !LibraryTypes.isType(begin.getParameter(0).getType(), "java.lang.Object")
                || !LibraryTypes.isType(begin.getParameter(1).getType(), DEFINITION)
                || !(begin.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration manager)
                || manager.getExtendedTypes().stream().noneMatch(type -> LibraryTypes.isType(type, MANAGER))) {
            return false;
        }
        Optional<String> transaction = holderOwner(connection, begin.getParameter(0), false);
        if (transaction.isEmpty()) {
            return false;
        }
        return manager.getMethodsByName("doRollback").stream()
                .filter(method -> callback(method, "doRollback", 1))
                .filter(method -> LibraryTypes.isType(method.getParameter(0).getType(), STATUS))
                .anyMatch(method -> hasRollback(method, transaction.get()));
    }

    private static boolean callback(MethodDeclaration method, String name, int arity) {
        return name.equals(method.getNameAsString()) && !method.isStatic()
                && (method.isPublic() || method.isProtected()) && method.getType().isVoidType()
                && method.getParameters().size() == arity && method.getBody().isPresent();
    }

    private static boolean hasRollback(MethodDeclaration callback, String transaction) {
        for (MethodCallExpr call : callback.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("rollback") || !call.getArguments().isEmpty()
                    || Nodes.isInNestedScope(call, callback) || !JdbcRollbackCalls.onNormalPath(call, callback)) {
                continue;
            }
            Node connection = JdbcReceivers.receiver(call, callback);
            if (holderOwner(connection, callback.getParameter(0), true).filter(transaction::equals).isPresent()) {
                return true;
            }
        }
        return false;
    }

    // Повторный DataSource.getConnection() может дать новое соединение, поэтому сверяем весь путь до holder.
    private static Optional<String> holderOwner(Node connection, Parameter parameter, boolean status) {
        Expression value = JdbcReceivers.valueOf(connection);
        Expression holder = receiver(value, "getConnection");
        Expression work = receiver(holder, "getConnectionHolder");
        if (!(work instanceof CastExpr cast) || !(cast.getType() instanceof ClassOrInterfaceType type)) {
            return Optional.empty();
        }
        Expression source = Nodes.unwrap(cast.getExpression());
        if (status) {
            source = receiver(source, "getTransaction");
        }
        if (source == null || LocalTypes.findDeclaration(source).orElse(null) != parameter) {
            return Optional.empty();
        }
        return Optional.of(type.getNameWithScope());
    }

    private static Expression receiver(Expression value, String getter) {
        if (!(value instanceof MethodCallExpr call) || !call.getNameAsString().equals(getter)
                || !call.getArguments().isEmpty()) {
            return null;
        }
        Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
        if (receiver != null && receiver.isNameExpr()) {
            return LocalTypes.stableLocal(receiver).flatMap(VariableDeclarator::getInitializer)
                    .map(Nodes::unwrap).orElse(receiver);
        }
        return receiver;
    }
}
