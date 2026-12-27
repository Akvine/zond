package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Проверяет время жизни конкретной записи в коллекции в пределах одного вызова. */
public record KeyMembership(MethodCallExpr insertion, Node owner, Node key, Node body, KeyHashInputs inputs) {
    private static final Set<String> INSERTIONS = Set.of("put", "putIfAbsent", "putFirst", "putLast");

    public static Optional<KeyMembership> of(MethodCallExpr call, ProjectClasses classes) {
        String name = call.getNameAsString();
        boolean map = INSERTIONS.contains(name) && call.getArguments().size() == 2;
        if (!map && !(name.equals("add") && call.getArguments().size() == 1)) {
            return Optional.empty();
        }
        Expression scope = call.getScope().orElse(null);
        Expression argument = Nodes.unwrap(call.getArgument(0));
        if (scope == null || (!reference(argument) && !argument.isObjectCreationExpr()) || !reference(scope)) {
            return Optional.empty();
        }
        Optional<KeyHashInputs> inputs = KeyHashInputs.of(argument, classes);
        if (inputs.isEmpty() || !KeyHashInputs.container(scope, map)) {
            return Optional.empty();
        }
        Node key = argument.isObjectCreationExpr() ? argument : origin(argument);
        Node owner = origin(scope);
        Node body = executionScope(call);
        if (key == null || owner == null || body == null || key == owner) {
            return Optional.empty();
        }
        return Optional.of(new KeyMembership(call, owner, key, body, inputs.get()));
    }

    public List<Expression> changes() {
        List<Expression> changes = new ArrayList<>();
        List<Expression> exits = new ArrayList<>();
        body.walk(Expression.class, operation -> {
            if (operation instanceof MethodCallExpr call && call.getScope().isPresent()) {
                Expression receiver = call.getScope().get();
                if (inputs.writes(call) && origin(receiver) == key || changesComponent(call, receiver)) {
                    changes.add(call);
                }
                if (removes(call) && origin(receiver) == owner) {
                    exits.add(call);
                }
            } else if (operation instanceof AssignExpr assignment) {
                Expression target = Nodes.unwrap(assignment.getTarget());
                if (reference(target) && origin(target) == key && origin(assignment.getValue()) != key) {
                    exits.add(assignment);
                } else if (fieldOfKey(target)) {
                    changes.add(assignment);
                }
            } else if (operation instanceof UnaryExpr update && ReachingDefinitions.isUpdate(update)
                    && fieldOfKey(Nodes.unwrap(update.getExpression()))) {
                changes.add(update);
            }
        });
        changes.removeIf(change -> !later(change) || exits.stream().anyMatch(exit -> endsBefore(exit, change)));
        return changes;
    }

    private boolean changesComponent(MethodCallExpr operation, Expression receiver) {
        for (KeyHashInputs.Component component : inputs.components()) {
            if (!component.mutators().contains(operation.getNameAsString())) {
                continue;
            }
            if (component.hasAccessor() && receiver instanceof MethodCallExpr accessor
                    && accessor.getArguments().isEmpty() && accessor.getNameAsString().equals(component.name())
                    && accessor.getScope().map(KeyMembership::origin).orElse(null) == key) {
                return true;
            }
            if (component.argument().isPresent() && reference(component.argument().get())) {
                Node alias = origin(component.argument().get());
                if (alias != null && alias == origin(receiver)
                        && body.findAll(AssignExpr.class).stream().noneMatch(assignment ->
                        origin(assignment.getTarget()) == alias && Evidence.between(
                                component.argument().get(), assignment, operation))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean removes(MethodCallExpr call) {
        return call.getNameAsString().equals("clear") && call.getArguments().isEmpty()
                || call.getNameAsString().equals("remove") && call.getArguments().size() == 1
                && origin(call.getArgument(0)) == key;
    }

    private boolean fieldOfKey(Expression target) {
        return target instanceof FieldAccessExpr access && inputs.fields().contains(access.getNameAsString())
                && origin(access.getScope()) == key;
    }

    private boolean endsBefore(Expression exit, Expression change) {
        return later(exit) && Evidence.before(exit, change)
                && (!Branches.isConditionalBefore(exit, change) || !Branches.isConditionalBefore(exit, insertion));
    }

    private boolean later(Expression other) {
        return executionScope(other) == body && Evidence.before(insertion, other);
    }

    private static Node executionScope(Node node) {
        for (Node scope = node; scope != null; scope = scope.getParentNode().orElse(null)) {
            if (scope instanceof LambdaExpr || scope instanceof CallableDeclaration<?>
                    || scope instanceof InitializerDeclaration) {
                return scope;
            }
        }
        return null;
    }

    private static boolean reference(Expression value) {
        Expression target = Nodes.unwrap(value);
        return target.isNameExpr() || target.isFieldAccessExpr() && target.asFieldAccessExpr().getScope().isThisExpr();
    }

    private static Node origin(Expression value) {
        return LocalTypes.aliasRoot(value).orElse(null);
    }
}
