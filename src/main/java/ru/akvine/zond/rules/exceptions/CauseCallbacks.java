package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.exceptions.ExceptionCauses.Value;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalTransform;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static ru.akvine.zond.rules.exceptions.ExceptionCauses.UNKNOWN;

/** Учитывает выполненный функциональный объект. Одно объявление callback не передаёт исключение. */
public final class CauseCallbacks {
    private final ExceptionCauses causes;

    public CauseCallbacks(ExceptionCauses causes) {
        this.causes = causes;
    }

    public Value supply(Expression argument, Map<String, Value> bindings, int depth) {
        Expression source = LocalTypes.initialExpression(argument);
        if (source instanceof LambdaExpr lambda && lambda.getParameters().isEmpty()) {
            Expression result = OptionalTransform.result(lambda);
            if (result != null) {
                return causes.value(result, bindings, depth - 1);
            }
        }
        return UNKNOWN;
    }

    public Value invoke(MethodCallExpr call, Expression receiver, Map<String, Value> bindings, CallFrame frame, int depth) {
        String method = call.getNameAsString();
        if (method.equals("get") && call.getArguments().isEmpty() && receiver instanceof LambdaExpr) {
            return supply(receiver, bindings, depth);
        }
        if (!method.equals("apply") && !method.equals("accept") && !method.equals("call") && !method.equals("run")) {
            return null;
        }
        if (receiver instanceof LambdaExpr lambda && lambda.getParameters().size() == call.getArguments().size()) {
            return lambda(call, lambda, bindings, depth);
        }
        if (receiver instanceof MethodReferenceExpr reference) {
            return reference(call, reference, bindings, frame, depth);
        }
        return null;
    }

    public Value lambda(MethodCallExpr call, LambdaExpr lambda, Map<String, Value> bindings, int depth) {
        Expression result = OptionalTransform.result(lambda);
        if (result == null) {
            return UNKNOWN;
        }
        Map<String, Value> nested = new HashMap<>(bindings);
        for (int i = 0; i < call.getArguments().size(); i++) {
            Value argument = causes.value(call.getArgument(i), bindings, depth - 1);
            ExceptionCauses.bind(nested, lambda.getParameter(i).getNameAsString(), argument);
        }
        if (result instanceof MethodCallExpr invocation && invocation.getNameAsString().equals("addSuppressed")) {
            causes.attach(invocation, nested, depth - 1);
            ExceptionCauses.propagate(nested, bindings);
            return UNKNOWN;
        }
        Value returned = causes.value(result, nested, depth - 1);
        ExceptionCauses.propagate(nested, bindings);
        return causes.returned(returned, bindings, call);
    }

    public Value reference(MethodCallExpr call, MethodReferenceExpr reference, Map<String, Value> bindings,
                           CallFrame frame, int depth) {
        String name = reference.getIdentifier();
        Expression scope = Nodes.unwrap(reference.getScope());
        if (name.equals("new") && scope.isTypeExpr()
                && scope.asTypeExpr().getType() instanceof ClassOrInterfaceType type) {
            List<Value> arguments = call.getArguments().stream()
                    .map(input -> causes.value(input, bindings, depth - 1)).toList();
            ExceptionConstructors.Result result = new ExceptionConstructors().inspect(
                    type, call.getArguments(), arguments, frame.facts());
            boolean kept = result.link() != ExceptionConstructors.Link.LOST && arguments.stream().anyMatch(Value::saved);
            return new Value(type.getNameAsString(), causes.allocation(call), kept, false, result.suppressionDisabled());
        }
        if ((name.equals("initCause") || name.equals("addSuppressed")) && call.getArguments().size() == 1) {
            Value receiver = scope.isTypeExpr() ? bindings.getOrDefault(scope.asTypeExpr().getType().asString(), UNKNOWN)
                    : causes.value(scope, bindings, depth - 1);
            Value linked = causes.value(call.getArgument(0), bindings, depth - 1);
            return causes.attach(name, receiver, linked, bindings);
        }
        if (scope.isTypeExpr()) {
            TypeDeclaration<?> type = ProjectDeclarations.of(reference)
                    .find(scope.asTypeExpr().getType().asString(), reference).orElse(null);
            if (type != null) {
                List<MethodDeclaration> targets = DeclaredMembers.of(type).methods(name).stream()
                        .filter(MethodDeclaration::isStatic)
                        .filter(method -> method.getParameters().size() == call.getArguments().size()).toList();
                if (targets.size() == 1) {
                    return causes.factoryAt(call, targets.getFirst(), bindings, depth - 1, false);
                }
            }
        }
        return UNKNOWN;
    }
}
