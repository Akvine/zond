package ru.akvine.zond.rules.resources;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Отправка задач через контейнер пула и через Spring Batch. */
public final class ExecutorConsumers {
    private static final String BATCH = "org.springframework.batch.core.launch.support.SimpleJobLauncher";
    private static final Set<String> STOP = Set.of("shutdown", "shutdownNow", "awaitTermination", "isShutdown", "isTerminated");
    private static final Set<String> SUBMISSION = Set.of("execute", "submit", "invokeAll", "invokeAny");

    private ExecutorConsumers() {
    }

    public static boolean batchOnly(List<SourceFile> files, ObjectCreationExpr origin) {
        if (!(Nodes.enclosingCallable(origin).orElse(null) instanceof MethodDeclaration factory)
                || !Annotations.has(factory, "Bean")
                || !(factory.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !Annotations.has(owner, "Configuration")
                || !(origin.getParentNode().orElse(null) instanceof VariableDeclarator pool)
                || factory.findAll(ReturnStmt.class).size() != 1
                || factory.findFirst(ReturnStmt.class, statement -> statement.getExpression()
                        .flatMap(LocalTypes::findDeclaration).orElse(null) == pool).isEmpty()) {
            return false;
        }
        // SimpleJobLauncher.run перехватывает TaskRejectedException и возвращает JobExecution со статусом FAILED.
        boolean found = false;
        for (SourceFile source : files) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!call.getNameAsString().equals(factory.getNameAsString())) {
                    continue;
                }
                if (!Nodes.isInside(call, owner) && call.getScope().isEmpty()
                        && call.findAncestor(ClassOrInterfaceDeclaration.class)
                        .flatMap(type -> MethodCalls.findCallee(call, type)).isPresent()) {
                    // Другая конфигурация может иметь собственный одноимённый метод.
                    continue;
                }
                if (!Nodes.isInside(call, owner) || MethodCalls.findCallee(call, owner).orElse(null) != factory
                        || !(call.getParentNode().orElse(null) instanceof MethodCallExpr setter)
                        || !setter.getNameAsString().equals("setTaskExecutor") || setter.getArguments().size() != 1
                        || setter.getArgument(0) != call || !simpleLauncher(setter)) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }

    private static boolean simpleLauncher(MethodCallExpr setter) {
        Expression receiver = setter.getScope().orElse(null);
        return receiver != null && LocalTypes.stableLocal(receiver).flatMap(VariableDeclarator::getInitializer)
                .filter(ObjectCreationExpr.class::isInstance).map(ObjectCreationExpr.class::cast)
                .filter(object -> object.getAnonymousClassBody().isEmpty()
                        && (object.getType().asString().equals(BATCH) || object.getType().asString().equals("SimpleJobLauncher")
                        && object.findCompilationUnit().filter(unit -> unit.getImports().stream()
                        .anyMatch(item -> item.getNameAsString().equals(BATCH))).isPresent())).isPresent();
    }

    public static boolean wrapped(List<SourceFile> files, ObjectCreationExpr wrapper, Predicate<MethodCallExpr> handled) {
        if (wrapper.getArguments().size() != 1 || !(wrapper.getParentNode().orElse(null) instanceof ReturnStmt)
                || !(Nodes.enclosingCallable(wrapper).orElse(null) instanceof MethodDeclaration factory)
                || !Annotations.has(factory, "Bean")
                || !(ProjectDeclarations.of(wrapper).find(wrapper.getType().getNameWithScope(), wrapper).orElse(null)
                instanceof RecordDeclaration record) || record.getParameters().size() != 1
                || !record.getMembers().isEmpty()) {
            return false;
        }
        String accessor = record.getParameter(0).getNameAsString();
        boolean found = false;
        for (SourceFile source : files) {
            for (MethodCallExpr read : source.nodesOf(MethodCallExpr.class)) {
                if (!read.getNameAsString().equals(accessor) || !read.getArguments().isEmpty()
                        || !isRecordAccessor(read, record)) {
                    continue;
                }
                Node use = read.getParentNode().orElse(null);
                if (use instanceof BinaryExpr test
                        && (test.getLeft().isNullLiteralExpr() || test.getRight().isNullLiteralExpr())) {
                    continue;
                }
                if (!(use instanceof MethodCallExpr call)) {
                    return false;
                }
                if (call.getScope().orElse(null) == read && STOP.contains(call.getNameAsString())) {
                    continue;
                }
                if (!submission(call, read) || !handled.test(call)) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }

    private static boolean submission(MethodCallExpr call, Expression pool) {
        if (call.getScope().orElse(null) == pool) {
            return SUBMISSION.contains(call.getNameAsString());
        }
        return call.getArguments().size() == 2 && call.getArgument(1) == pool
                && Set.of("runAsync", "supplyAsync").contains(call.getNameAsString())
                && MethodCalls.isStaticCallOn(call, "java.util.concurrent.CompletableFuture");
    }

    private static boolean isRecordAccessor(MethodCallExpr call, RecordDeclaration record) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null || LocalTypes.typeOf(scope).filter(record.getNameAsString()::equals).isEmpty()) {
            return false;
        }
        return ProjectDeclarations.of(scope).find(record.getNameAsString(), scope).orElse(null) == record;
    }
}
