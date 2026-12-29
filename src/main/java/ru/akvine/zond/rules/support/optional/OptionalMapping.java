package ru.akvine.zond.rules.support.optional;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.OptionalTransform;
import ru.akvine.zond.rules.support.optional.OptionalResults.Result;

import java.util.List;

/** Точные преобразования элемента для стандартных операций String и простых ссылок на локальные методы. */
public final class OptionalMapping {
    private OptionalMapping() {
    }

    public static Result reference(OptionalResults proof, MethodCallExpr call, MethodReferenceExpr reference,
                                   Result before, int depth) {
        if (OptionalTransform.owner(reference, "java.lang.String") && before.text() != null) {
            return string(call.getNameAsString(), reference.getIdentifier(), before);
        }
        if (!call.getNameAsString().equals("map")) {
            return Result.UNKNOWN;
        }
        TypeDeclaration<?> owner = reference.findAncestor(TypeDeclaration.class).orElse(null);
        if (owner == null || !reference.getScope().isThisExpr()
                && MethodReferences.scopeType(reference).filter(owner.getNameAsString()::equals).isEmpty()) {
            return Result.UNKNOWN;
        }
        List<MethodDeclaration> candidates = DeclaredMembers.of(owner).methods(reference.getIdentifier());
        if (candidates.size() != 1) {
            return Result.UNKNOWN;
        }
        MethodDeclaration method = candidates.getFirst();
        if (!CallFrame.fixed(method) || method.getParameters().size() != 1 || method.getParameter(0).isVarArgs()
                || !LibraryTypes.isType(method.getParameter(0).getType(), "java.lang.String")) {
            return Result.UNKNOWN;
        }
        BlockStmt body = method.getBody().orElseThrow();
        if (body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt result)) {
            return Result.UNKNOWN;
        }
        Expression returned = result.getExpression().orElse(null);
        if (returned == null) {
            return Result.UNKNOWN;
        }
        ArgumentFacts facts = new ArgumentFacts().lambda(method.getParameter(0), before.text());
        CallFrame frame = new CallFrame(facts, new LocalDefinitions(method, facts), null, method, null);
        return OptionalOperators.mapped(proof, returned, frame, depth + 1);
    }

    public static Result string(String operation, String method, Result input) {
        String text = input.text();
        if (operation.equals("filter")) {
            return switch (method) {
                case "isBlank" -> text.isBlank() ? input : Result.EMPTY;
                case "isEmpty" -> text.isEmpty() ? input : Result.EMPTY;
                default -> Result.UNKNOWN;
            };
        }
        if (operation.equals("map")) {
            return switch (method) {
                case "strip" -> Result.known(text.strip());
                case "stripLeading" -> Result.known(text.stripLeading());
                case "stripTrailing" -> Result.known(text.stripTrailing());
                case "trim" -> Result.known(text.trim());
                case "toString" -> input;
                default -> Result.UNKNOWN;
            };
        }
        return Result.UNKNOWN;
    }
}
