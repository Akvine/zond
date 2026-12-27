package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** От источника элемента к владельцу: задача, контейнер ожидаемых задач либо реестр отмены. */
public record TaskGroup(Expression value, Kind kind, String field) {
    public enum Kind {
        TASK, COLLECTION, REGISTRY
    }

    public static TaskGroup single(Expression task) {
        return new TaskGroup(task, Kind.TASK, "");
    }

    public TaskGroup argument(Expression actual) {
        return new TaskGroup(actual, kind, field);
    }

    public TaskGroup enclosingCollection() {
        if (kind != Kind.TASK) {
            return this;
        }
        Expression collection = container(value);
        return collection == null ? this : new TaskGroup(collection, Kind.COLLECTION, "");
    }

    public static Expression container(Expression item) {
        Node origin = LocalTypes.aliasRoot(item).orElse(null);
        Expression source = origin == null ? null : ElementTypes.iteratedBy(origin).orElse(null);
        if (source == null && origin instanceof Parameter parameter
                && parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda
                && lambda.getParameters().size() == 2 && lambda.getParameter(1) == parameter
                && lambda.getParentNode().orElse(null) instanceof MethodCallExpr call
                && Evidence.named(call, "forEach")) {
            source = call.getScope().orElse(null);
        }
        if (source == null && LocalTypes.initialExpression(item) instanceof MethodCallExpr get
                && Evidence.named(get, "get") && get.getArguments().size() == 1) {
            source = get.getScope().orElse(null);
        }
        if (source instanceof MethodCallExpr view && Evidence.named(view, "values", "stream", "parallelStream")) {
            return view.getScope().orElse(null);
        }
        return source;
    }

    public TaskGroup owner(CallGraph graph, MethodCallExpr before) {
        if (kind == Kind.REGISTRY) {
            return this;
        }
        if (kind == Kind.TASK) {
            TaskGroup registered = registration(value, before);
            return registered != null ? registered : factory(graph, value);
        }
        if (LocalTypes.stableLocal(value).filter(TaskGroup::startsEmpty).isEmpty()) {
            return null;
        }
        Node scope = Nodes.enclosingCallable(before).orElse(null);
        if (scope == null) {
            return null;
        }
        TaskGroup expected = null;
        for (MethodCallExpr operation : scope.findAll(MethodCallExpr.class)) {
            if (!Evidence.before(operation, before) || ConstantValues.isUnreachable(operation, scope)) {
                continue;
            }
            if (operation.getArguments().stream().anyMatch(arg -> FutureTasks.same(value, arg))) {
                return null;
            }
            if (operation.getScope().filter(receiver -> FutureTasks.same(value, receiver)).isEmpty()) {
                continue;
            }
            if (Evidence.named(operation, "get", "size", "isEmpty", "contains", "clear", "values")) {
                continue;
            }
            if (!Evidence.named(operation, "put", "add", "set") || operation.getArguments().isEmpty()) {
                return null;
            }
            Expression member = operation.getArguments().getLast().orElseThrow();
            TaskGroup tracking = registration(member, operation);
            if (tracking == null) {
                tracking = factory(graph, member);
            }
            if (tracking == null || expected != null && !expected.sameGroup(tracking)) {
                return null;
            }
            expected = tracking;
        }
        return expected;
    }

    private static boolean startsEmpty(VariableDeclarator variable) {
        Expression init = variable.getInitializer().map(Nodes::unwrap).orElse(null);
        return init instanceof ObjectCreationExpr collection && collection.getArguments().isEmpty()
                && collection.getAnonymousClassBody().isEmpty();
    }

    private static TaskGroup factory(CallGraph graph, Expression member) {
        if (!(LocalTypes.initialExpression(member) instanceof MethodCallExpr create)) {
            return null;
        }
        MethodDeclaration method = uniqueTarget(graph, create);
        if (method == null) {
            return null;
        }
        TaskGroup found = null;
        for (ReturnStmt exit : method.findAll(ReturnStmt.class)) {
            if (Nodes.isInNestedScope(exit, method) || exit.getExpression().isEmpty()
                    || ConstantValues.isUnreachable(exit, method)) {
                continue;
            }
            Expression result = Nodes.unwrap(exit.getExpression().get());
            if (result instanceof MethodCallExpr ready && Evidence.named(ready, "failedFuture", "completedFuture")
                    && FutureInputs.factory(ready)) {
                continue;
            }
            TaskGroup group = registration(result, exit);
            if (group == null) {
                return null;
            }
            int position = method.getParameters().indexOf(LocalTypes.aliasRoot(group.value()).orElse(null));
            if (position < 0 || position >= create.getArguments().size()) {
                return null;
            }
            TaskGroup candidate = group.argument(create.getArgument(position));
            if (found != null && !found.sameGroup(candidate)) {
                return null;
            }
            found = candidate;
        }
        return found;
    }

    private static TaskGroup registration(Expression task, Node before) {
        if (!task.isNameExpr()) {
            return null;
        }
        Node statement = before;
        while (statement != null && !(statement instanceof Statement)) {
            statement = statement.getParentNode().orElse(null);
        }
        if (statement == null || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return null;
        }
        for (Statement earlier : block.getStatements()) {
            if (earlier == statement) {
                break;
            }
            if (!earlier.isExpressionStmt() || !(earlier.asExpressionStmt().getExpression() instanceof MethodCallExpr add)
                    || !Evidence.named(add, "add", "put") || add.getArguments().isEmpty()
                    || !FutureTasks.same(add.getArguments().getLast().orElseThrow(), task)
                    || !(add.getScope().orElse(null) instanceof FieldAccessExpr target)) {
                continue;
            }
            return new TaskGroup(target.getScope(), Kind.REGISTRY, target.getNameAsString());
        }
        return null;
    }

    public static MethodDeclaration uniqueTarget(CallGraph graph, MethodCallExpr call) {
        List<MethodDeclaration> targets = graph.targetsOf(call);
        return targets.size() == 1 ? targets.getFirst() : null;
    }

    private boolean sameGroup(TaskGroup other) {
        return kind == other.kind && field.equals(other.field) && FutureTasks.same(value, other.value);
    }
}
