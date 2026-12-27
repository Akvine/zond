package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

/** Счётчик от нуля расходится с живым размером очереди, если тело извлекает её элементы. */
public final class QueueIteration {
    private static final Set<String> REMOVE = Set.of("remove", "removeFirst", "removeLast", "pop",
            "poll", "pollFirst", "pollLast", "take", "takeFirst", "takeLast");

    private QueueIteration() {
    }

    public static void inspect(Review scan) {
        for (SourceFile source : scan.context().sources()) {
            for (ForStmt loop : source.nodesOf(ForStmt.class)) {
                if (loop.getCompare().orElse(null) instanceof BinaryExpr test && loop.getUpdate().size() == 1
                        && loop.getInitialization().size() == 1 && loop.getUpdate().get(0) instanceof UnaryExpr update) {
                    check(scan, loop, test, update);
                }
            }
        }
    }

    private static void check(Review scan, ForStmt loop, BinaryExpr test, UnaryExpr update) {
        if (test.getOperator() != BinaryExpr.Operator.LESS && test.getOperator() != BinaryExpr.Operator.GREATER
                || update.getOperator() != UnaryExpr.Operator.POSTFIX_INCREMENT
                && update.getOperator() != UnaryExpr.Operator.PREFIX_INCREMENT
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr declaration)
                || declaration.getVariables().size() != 1) {
            return;
        }
        VariableDeclarator index = declaration.getVariable(0);
        Expression control = test.getOperator() == BinaryExpr.Operator.LESS ? test.getLeft() : test.getRight();
        Expression bound = test.getOperator() == BinaryExpr.Operator.LESS ? test.getRight() : test.getLeft();
        if (!(Nodes.unwrap(bound) instanceof MethodCallExpr size) || !size.getNameAsString().equals("size")
                || size.getScope().isEmpty() || !size.getArguments().isEmpty()
                || index.getInitializer().map(SearchInput::literal).filter(Long.valueOf(0)::equals).isEmpty()
                || !Nodes.text(control).equals(index.getNameAsString())
                || !Nodes.text(update.getExpression()).equals(index.getNameAsString())) {
            return;
        }
        Expression queue = size.getScope().get();
        if (!isQueue(queue) || loop.getBody().findFirst(BreakStmt.class).isPresent()
                || loop.getBody().findFirst(ReturnStmt.class).isPresent()) {
            return;
        }
        int change = 0;
        int offered = 0;
        for (MethodCallExpr call : loop.getBody().findAll(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            if (call.getScope().isEmpty() || !SearchInput.same(queue, call.getScope().get())
                    || Nodes.enclosingLoop(call).orElse(null) != loop || CodeContexts.isConditionalInIteration(call)) {
                continue;
            }
            if (REMOVE.contains(name) && call.getArguments().isEmpty()) {
                change--;
            } else if (QueueTypes.inserts(name) && call.getArguments().size() == 1) {
                if (name.startsWith("offer")) {
                    offered++;
                } else {
                    change++;
                }
            }
        }
        // offer() может отказать. При перекладывании элементов число успешно добавленных
        // значений может уравновесить число удалённых.
        if (change > 0 || change + offered < 0) {
            String risk = change < 0 ? "Можно пропустить часть исходных элементов" : "Цикл может не завершиться";
            scan.report(size, risk + ". Для обработки одного уровня сохраните начальный размер до цикла");
        }
    }

    private static boolean isQueue(Expression receiver) {
        Expression value = LocalTypes.initialExpression(receiver);
        if (value instanceof ObjectCreationExpr creation) {
            return !QueueTypes.implementation(creation).isEmpty();
        }
        String type = LocalTypes.typeOf(value).orElse("");
        return switch (type) {
            case "Queue", "Deque", "LinkedList", "Stack", "ArrayDeque", "PriorityQueue" ->
                    LibraryTypes.isType(value, "java.util." + type);
            case "BlockingQueue", "BlockingDeque", "ConcurrentLinkedQueue", "ConcurrentLinkedDeque",
                    "ArrayBlockingQueue", "LinkedBlockingQueue", "LinkedBlockingDeque", "PriorityBlockingQueue" ->
                    LibraryTypes.isType(value, "java.util.concurrent." + type);
            default -> false;
        };
    }
}
