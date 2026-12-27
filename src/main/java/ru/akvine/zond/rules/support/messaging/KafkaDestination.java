package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.List;

/** Выводим назначение только если все достижимые возвраты дают один и тот же результат. */
public final class KafkaDestination {
    public enum Result {
        SOURCE_TOPIC, NO_TOPIC, OTHER
    }

    private static final String TOPIC_PARTITION = "org.apache.kafka.common.TopicPartition";

    private KafkaDestination() {
    }

    public static Result resolve(Review scan, ObjectCreationExpr recoverer) {
        if (recoverer.getArguments().size() < 2) {
            return Result.OTHER;
        }
        Expression resolver = LocalTypes.initialExpression(recoverer.getArgument(recoverer.getArguments().size() - 1));
        if (resolver instanceof LambdaExpr lambda && lambda.getParameters().size() == 2) {
            Parameter record = lambda.getParameter(0);
            if (lambda.getExpressionBody().isPresent()) {
                return destination(record, lambda.getExpressionBody().get(), 0);
            }
            return exits(lambda.getBody(), record);
        }
        if (resolver instanceof MethodReferenceExpr reference) {
            MethodDeclaration method = referenced(scan, reference);
            if (method != null && method.getBody().isPresent()) {
                return exits(method.getBody().get(), method.getParameter(0));
            }
        }
        return Result.OTHER;
    }

    private static MethodDeclaration referenced(Review scan, MethodReferenceExpr reference) {
        Expression scope = reference.getScope();
        ClassOrInterfaceDeclaration owner = Messaging.ownerOf(reference).orElse(null);
        if (!scope.isThisExpr() && (owner == null || !scope.toString().equals(owner.getNameAsString()))) {
            String type = LocalTypes.typeOf(scope).orElse(scope.toString());
            owner = scan.classes().find(type).orElse(null);
        }
        if (owner == null) {
            return null;
        }
        List<MethodDeclaration> candidates = owner.getMethodsByName(reference.getIdentifier()).stream()
                .filter(method -> method.getParameters().size() == 2)
                .filter(method -> LocalTypes.typeName(method.getParameter(0).getType()).equals("ConsumerRecord"))
                .toList();
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    private static Result exits(Statement body, Parameter record) {
        if (ConstantValues.isReassigned(record)) {
            return Result.OTHER;
        }
        Result result = null;
        for (ReturnStmt exit : body.findAll(ReturnStmt.class)) {
            if (Nodes.isInNestedScope(exit, body) || ConstantValues.isUnreachable(exit, body)) {
                continue;
            }
            Result current = exit.getExpression().map(value -> destination(record, value, 0)).orElse(Result.OTHER);
            if (current == Result.OTHER || result != null && result != current) {
                return Result.OTHER;
            }
            result = current;
        }
        return result == null ? Result.OTHER : result;
    }

    private static Result destination(Parameter record, Expression expression, int depth) {
        Expression target = LocalTypes.initialExpression(expression);
        if (target.isNullLiteralExpr()) {
            return Result.NO_TOPIC;
        }
        if (target instanceof ConditionalExpr choice && depth < 4) {
            Boolean value = ConstantValues.condition(choice.getCondition()).orElse(null);
            if (value != null) {
                return destination(record, value ? choice.getThenExpr() : choice.getElseExpr(), depth + 1);
            }
            Result first = destination(record, choice.getThenExpr(), depth + 1);
            return first != Result.OTHER && first == destination(record, choice.getElseExpr(), depth + 1)
                    ? first : Result.OTHER;
        }
        if (!(target instanceof ObjectCreationExpr partition) || partition.getArguments().size() != 2
                || !LibraryTypes.isType(partition.getType(), TOPIC_PARTITION)) {
            return Result.OTHER;
        }
        Expression name = LocalTypes.initialExpression(partition.getArgument(0));
        if (name instanceof MethodCallExpr call && Evidence.named(call, "topic") && call.getArguments().isEmpty()
                && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == record) {
            return Result.SOURCE_TOPIC;
        }
        return Result.OTHER;
    }
}
