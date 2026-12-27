package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.iteration.IterationView;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class CollectionModificationInForEachRule extends AbstractRule {
    private static final String FOR_EACH = "forEach";
    private static final String REMOVE = "remove";
    // Проверку изменений делает next(), а после удаления предпоследнего элемента hasNext() уже возвращает false
    private static final String SILENT_SKIP = ", а если удален предпоследний элемент, исключения не будет вовсе -"
            + " цикл молча закончится, и последний элемент останется необработанным";
    private static final Set<String> MAP_VIEWS = Set.of("keySet", "values", "entrySet");
    private static final Set<String> MODIFYING_METHODS = Set.of(
            "add", "addAll", "addFirst", "addLast", "remove", "removeAll", "removeIf", "retainAll", "clear",
            "push", "pop", "poll", "removeFirst", "removeLast", "offer", "offerFirst", "offerLast", "pollFirst", "pollLast");
    // Лямбда, которую вызовут потом, а не во время обхода: sendRequest(request, createCallback(() -> ...))
    private static final Pattern CALLBACK = Pattern.compile(".*([Cc]allback|[Ll]istener|Async).*|(then|when|on)[A-Z].*"
            + "|submit|execute|schedule|scheduleAtFixedRate|scheduleWithFixedDelay|subscribe");

    @Override
    public String code() {
        return RuleCodes.COLLECTION_MODIFICATION_IN_FOR_EACH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет изменение коллекции внутри for-each по ней же";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();

        for (ForEachStmt loop : sourceFile.nodesOf(ForEachStmt.class)) {
            iteratedCollection(loop.getIterable())
                    .ifPresent(collection -> report(sourceFile, loop.getBody(), collection, violations));
        }

        // list.forEach(item -> list.remove(item))
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (FOR_EACH.equals(call.getNameAsString()) && call.getArguments().size() == 1) {
                call.getScope()
                        .flatMap(this::iteratedCollection)
                        .ifPresent(collection -> report(sourceFile, call.getArgument(0), collection, violations));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private void report(SourceFile sourceFile, Node body, Expression iterated, List<Violation> violations) {
        List<MethodCallExpr> writes = body.findAll(MethodCallExpr.class,
                call -> MODIFYING_METHODS.contains(call.getNameAsString()) && call.getScope().isPresent());
        if (writes.isEmpty()) {
            return;
        }
        String collection = name(iterated).orElseThrow();
        IterationView source = IterationView.of(iterated);
        if (source.concurrent()) {
            return;
        }
        for (MethodCallExpr call : writes) {
            boolean modifies = source.same(IterationView.of(call.getScope().orElseThrow()));
            if (modifies && !isFollowedByExit(call, body) && !isInCallback(call, body)) {
                violations.add(violation(sourceFile, call,
                        "Коллекция '" + collection + "' изменяется методом " + call.getNameAsString()
                                + " внутри обхода по ней же. Возможен пропуск элементов или ConcurrentModificationException"
                                + (REMOVE.equals(call.getNameAsString()) && body instanceof Statement ? SILENT_SKIP : "")
                                + "; используйте Iterator.remove(), removeIf() или копию коллекции"));
            }
        }
    }

    // Изменение внутри лямбды, отданной обработчиком на потом: к моменту ее вызова обход уже закончен
    private boolean isInCallback(MethodCallExpr call, Node body) {
        Node current = call.getParentNode().orElse(null);
        while (current != null && current != body) {
            if (current instanceof LambdaExpr && current.getParentNode().orElse(null) instanceof MethodCallExpr owner
                    && CALLBACK.matcher(owner.getNameAsString()).matches()) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    // items, this.items, map.keySet() / values() / entrySet()
    private Optional<Expression> iteratedCollection(Expression iterable) {
        Expression value = Nodes.unwrap(iterable);
        if (value.isMethodCallExpr() && MAP_VIEWS.contains(value.asMethodCallExpr().getNameAsString())) {
            value = value.asMethodCallExpr().getScope().map(Nodes::unwrap).orElse(value);
        }
        return name(value).isPresent() ? Optional.of(value) : Optional.empty();
    }

    private Optional<String> name(Expression expression) {
        if (expression.isNameExpr()) {
            return Optional.of(expression.asNameExpr().getNameAsString());
        }
        if (expression.isFieldAccessExpr()) {
            return Optional.of(expression.asFieldAccessExpr().getNameAsString());
        }
        return Optional.empty();
    }

    // list.remove(item); break; - обход на этом заканчивается, исключения не будет
    private boolean isFollowedByExit(MethodCallExpr call, Node body) {
        if (body instanceof LambdaExpr) {
            return false;
        }
        Node statement = call;
        while (statement != null && !(statement instanceof Statement)) {
            statement = statement.getParentNode().orElse(null);
        }
        if (statement == null || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }

        int next = block.getStatements().indexOf(statement) + 1;
        return next < block.getStatements().size()
                && (block.getStatement(next).isBreakStmt() || block.getStatement(next).isReturnStmt()
                || block.getStatement(next).isThrowStmt());
    }
}
