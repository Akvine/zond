package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;

import java.util.Set;

public final class ExecutorContexts {
    private static final Set<String> LIFECYCLE = Set.of(
            "shutdown", "shutdownNow", "awaitTermination", "isShutdown", "isTerminated", "close");
    private static final Set<String> PERIODIC = Set.of("scheduleAtFixedRate", "scheduleWithFixedDelay");
    private static final Set<String> SUBMISSION = Set.of("submit", "execute", "schedule", "invokeAll", "invokeAny");
    private static final Set<String> WRITES = Set.of("put", "putCloseable", "setContextMap", "putAll");
    private static final Set<String> HOLDERS = Set.of("MDC", "ThreadContext", "org.slf4j.MDC",
            "org.apache.logging.log4j.ThreadContext");

    private ExecutorContexts() {
    }

    public static boolean writes(MethodCallExpr call) {
        return WRITES.contains(call.getNameAsString()) && call.getScope()
                .filter(scope -> HOLDERS.contains(scope.toString())).isPresent();
    }

    /** Проверяем тот же экземпляр пула. Настройка одного исполнителя не распространяется на соседний. */
    public static boolean independentOrDecorated(SourceFile file, Expression creation) {
        VariableDeclarator pool = assignedPool(creation);
        if (pool == null) {
            return false;
        }
        boolean accounted = false;
        boolean decorated = false;
        boolean unknownUse = false;
        for (Expression use : file.nodesOf(Expression.class)) {
            if (!use.isNameExpr() && !use.isFieldAccessExpr()
                    || !MethodCalls.receiverName(use).equals(pool.getNameAsString())
                    || LocalTypes.findDeclaration(use).orElse(null) != pool) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof AssignExpr assignment && assignment.getTarget() == use && assignment.getValue() == creation) {
                continue;
            }
            if (parent instanceof BinaryExpr check
                    && (check.getOperator() == BinaryExpr.Operator.NOT_EQUALS || check.getOperator() == BinaryExpr.Operator.EQUALS)
                    && (check.getLeft().isNullLiteralExpr() || check.getRight().isNullLiteralExpr())) {
                continue;
            }
            if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != use) {
                unknownUse = true;
                continue;
            }
            String name = call.getNameAsString();
            if (LIFECYCLE.contains(name)) {
                continue;
            }
            if (name.equals("setTaskDecorator") && call.getArguments().size() == 1
                    && !call.getArgument(0).isNullLiteralExpr()) {
                decorated = true;
            } else if (PERIODIC.contains(name) && registeredAtStartup(call) && confined(pool)) {
                accounted = true;
            } else if (SUBMISSION.contains(name) && !call.getArguments().isEmpty()
                    && call.getArgument(0).findFirst(MethodCallExpr.class, ExecutorContexts::restoresContext).isPresent()) {
                accounted = true;
            } else {
                unknownUse = true;
            }
        }
        return decorated || accounted && !unknownUse;
    }

    private static boolean restoresContext(MethodCallExpr call) {
        return writes(call) && (call.getNameAsString().equals("setContextMap") || call.getNameAsString().equals("putAll"));
    }

    private static boolean registeredAtStartup(MethodCallExpr call) {
        Node enclosing = Nodes.enclosingCallable(call).orElse(null);
        return enclosing instanceof ConstructorDeclaration || enclosing instanceof MethodDeclaration method
                && Annotations.has(method, "PostConstruct");
    }

    private static boolean confined(VariableDeclarator pool) {
        return !(pool.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || field.isPrivate() && !Annotations.has(field, "Getter")
                && field.findAncestor(ClassOrInterfaceDeclaration.class)
                        .filter(type -> Annotations.has(type, "Getter") || Annotations.has(type, "Data")).isEmpty();
    }

    private static VariableDeclarator assignedPool(Expression creation) {
        Node parent = creation.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator variable) {
            return variable;
        }
        if (parent instanceof AssignExpr assignment && assignment.getValue() == creation
                && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) instanceof VariableDeclarator variable) {
            return variable;
        }
        return null;
    }
}
