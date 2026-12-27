package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

/** Проверяет возврат прежнего загрузчика и при исключении в пользовательской задаче. */
public final class ThreadLoaders {
    private static final String SET = "setContextClassLoader";

    private ThreadLoaders() {
    }

    public static void inspect(Review scan) {
        scan.calls(SET).filter(ThreadLoaders::change).filter(call -> !savedLoader(call, call))
                .filter(call -> !launcher(call)).filter(call -> !restored(call))
                .forEach(call -> scan.report(call, "После задачи поток может удерживать чужой ClassLoader. "
                        + "Сохраните getContextClassLoader() до переключения и верните прежнее значение в finally"));
    }

    private static boolean launcher(MethodCallExpr call) {
        return Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration method
                && method.isStatic() && method.getNameAsString().equals("main")
                && !Nodes.isInNestedScope(call, method);
    }

    private static boolean current(Expression receiver) {
        return ReferenceOrigins.source(receiver) instanceof MethodCallExpr thread
                && thread.getNameAsString().equals("currentThread") && thread.getArguments().isEmpty()
                && LibrarySymbols.qualified(thread, "java.lang.Thread");
    }

    private static boolean change(MethodCallExpr call) {
        return call.getNameAsString().equals(SET) && call.getArguments().size() == 1
                && call.getScope().filter(ThreadLoaders::current).isPresent();
    }

    private static boolean savedLoader(MethodCallExpr setter, MethodCallExpr before) {
        return ReferenceOrigins.source(setter.getArgument(0)) instanceof MethodCallExpr read
                && read.getNameAsString().equals("getContextClassLoader") && read.getArguments().isEmpty()
                && read.getScope().filter(ThreadLoaders::current).isPresent()
                && Nodes.enclosingCallable(read).orElse(null) == Nodes.enclosingCallable(before).orElse(null)
                && (Nodes.isInside(read, before) || read.getBegin().isPresent() && before.getBegin().isPresent()
                && read.getBegin().get().isBefore(before.getBegin().get()));
    }

    private static boolean restored(MethodCallExpr call) {
        Node boundary = Nodes.enclosingCallable(call).orElse(null);
        for (Node node = call; node != null && node != boundary; node = node.getParentNode().orElse(null)) {
            Node parent = node.getParentNode().orElse(null);
            if (parent instanceof TryStmt guard && node != guard.getFinallyBlock().orElse(null)
                    && restoration(guard, call)) {
                return true;
            }
            if (parent instanceof BlockStmt block && node instanceof Statement current && immediate(call, current)) {
                int next = block.getStatements().indexOf(current) + 1;
                if (next < block.getStatements().size()) {
                    Statement following = block.getStatement(next);
                    if (following instanceof TryStmt guard && restoration(guard, call)
                            || isRestore(following, call)) {
                        return true;
                    }
                }
            }
            if (node instanceof Expression expression && expression.isLambdaExpr()) {
                break;
            }
        }
        return false;
    }

    private static boolean immediate(MethodCallExpr call, Statement statement) {
        return statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() == call;
    }

    private static boolean restoration(TryStmt guard, MethodCallExpr call) {
        BlockStmt cleanup = guard.getFinallyBlock().orElse(null);
        if (cleanup != null) {
            for (Statement statement : cleanup.getStatements()) {
                if (isRestore(statement, call)) {
                    return true;
                }
                if (!statement.isEmptyStmt()) {
                    return false;
                }
            }
        }
        return false;
    }

    private static boolean isRestore(Statement statement, MethodCallExpr original) {
        return statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call
                && change(call) && savedLoader(call, original);
    }
}
