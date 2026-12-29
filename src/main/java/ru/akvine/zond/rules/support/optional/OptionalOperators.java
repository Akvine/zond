package ru.akvine.zond.rules.support.optional;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalPresence;
import ru.akvine.zond.rules.support.OptionalTransform;
import ru.akvine.zond.rules.support.optional.OptionalResults.Result;

import java.util.List;

/** Различает потерю элемента в filter, map и flatMap и выбор запасного Optional через or. */
public final class OptionalOperators {
    private OptionalOperators() {
    }

    public static Result apply(OptionalResults proof, MethodCallExpr call, CallFrame frame, int depth) {
        Expression receiver = call.getScope().orElseThrow();
        Result before = proof.resolve(receiver, frame, depth + 1);
        Expression function = Nodes.unwrap(call.getArgument(0));
        if (call.getNameAsString().equals("or")) {
            if (before.present()) {
                return before;
            }
            // При неизвестном содержимом исходного Optional конкретное значение результата тоже неизвестно.
            Result alternative = supplied(proof, LocalTypes.initialExpression(function), frame, depth);
            return before == Result.EMPTY ? alternative : alternative.present() ? Result.PRESENT : Result.UNKNOWN;
        }
        if (!before.present()) {
            return before;
        }
        if (function instanceof MethodReferenceExpr reference) {
            Result mapped = OptionalMapping.reference(proof, call, reference, before, depth);
            if (mapped != Result.UNKNOWN) {
                return mapped;
            }
        }
        if (OptionalPresence.keepsValue(call, function)) {
            return call.getNameAsString().equals("filter") ? before : Result.PRESENT;
        }
        if (!(function instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return Result.UNKNOWN;
        }
        Parameter parameter = lambda.getParameter(0);
        Expression result = OptionalTransform.result(lambda);
        if (result == null || ConstantValues.isReassigned(parameter)) {
            return Result.UNKNOWN;
        }
        ArgumentFacts facts = frame.facts().lambda(parameter, before.text());
        CallFrame inner = new CallFrame(facts, frame.definitions(), frame.call(), frame.method(), frame.outer());
        return switch (call.getNameAsString()) {
            case "filter" -> facts.condition(result).map(keep -> keep ? before : Result.EMPTY).orElse(Result.UNKNOWN);
            case "map" -> mapped(proof, result, inner, depth);
            case "flatMap" -> proof.resolve(result, inner, depth + 1);
            default -> Result.UNKNOWN;
        };
    }

    public static Result mapped(OptionalResults proof, Expression value, CallFrame frame, int depth) {
        if (depth >= 12) {
            return Result.UNKNOWN;
        }
        Expression current = Nodes.unwrap(value);
        if (current instanceof ConditionalExpr choice) {
            Boolean known = frame.facts().condition(choice.getCondition()).orElse(null);
            if (known == null) {
                return mapped(proof, choice.getThenExpr(), frame, depth + 1)
                        .merge(mapped(proof, choice.getElseExpr(), frame, depth + 1));
            }
            return mapped(proof, known ? choice.getThenExpr() : choice.getElseExpr(), frame, depth + 1);
        }
        if (current instanceof MethodCallExpr call && call.getScope().isPresent()
                && call.getArguments().size() == 1
                && (call.getNameAsString().equals("toUpperCase") || call.getNameAsString().equals("toLowerCase"))
                && (frame.facts().text(call.getScope().get()) != null || LibraryTypes.isType(call.getScope().get(), "java.lang.String"))) {
            return Result.PRESENT;
        }
        return proof.nullable(current, frame, depth + 1);
    }

    public static boolean fallback(MethodCallExpr call) {
        return call.getArguments().size() == 1 && (call.getNameAsString().equals("orElse")
                || call.getNameAsString().equals("orElseGet")) && call.getScope().filter(OptionalResults::optional).isPresent();
    }

    /** Только известный выбор ветви позволяет сохранить конкретное значение после разворачивания. */
    public static Result unwrapped(OptionalResults proof, MethodCallExpr call, CallFrame frame, int depth) {
        Result primary = proof.resolve(call.getScope().orElseThrow(), frame, depth + 1);
        if (primary.present()) {
            return primary;
        }
        Expression other = Nodes.unwrap(call.getArgument(0));
        if (call.getNameAsString().equals("orElseGet")) {
            Expression supplier = LocalTypes.initialExpression(other);
            if (!(supplier instanceof LambdaExpr lambda) || lambda.getParameters().size() != 0) {
                return Result.UNKNOWN;
            }
            other = OptionalTransform.result(lambda);
            if (other == null) {
                return Result.UNKNOWN;
            }
        }
        Result alternative = proof.nullable(other, frame, depth + 1);
        if (primary == Result.EMPTY) {
            return alternative;
        }
        return alternative.present() ? Result.PRESENT : Result.UNKNOWN;
    }

    public static Result supplied(OptionalResults proof, Expression function, CallFrame frame, int depth) {
        if (function instanceof LambdaExpr lambda && lambda.getParameters().isEmpty()) {
            return proof.resolve(OptionalTransform.result(lambda), frame, depth + 1);
        }
        if (!(function instanceof MethodReferenceExpr reference)) {
            return Result.UNKNOWN;
        }
        TypeDeclaration<?> owner = reference.findAncestor(TypeDeclaration.class).orElse(null);
        if (owner == null || !reference.getScope().isThisExpr()
                && MethodReferences.scopeType(reference).filter(owner.getNameAsString()::equals).isEmpty()) {
            return Result.UNKNOWN;
        }
        List<MethodDeclaration> candidates = DeclaredMembers.of(owner).methods(reference.getIdentifier()).stream()
                .filter(method -> method.getParameters().isEmpty()).toList();
        if (candidates.size() != 1) {
            return Result.UNKNOWN;
        }
        MethodDeclaration method = candidates.getFirst();
        return CallFrame.fixed(method) && OptionalResults.returnsOptional(method)
                ? proof.returns(method, new CallFrame(function), depth + 1) : Result.UNKNOWN;
    }
}
