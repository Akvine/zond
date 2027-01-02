package ru.akvine.zond.rules.support.optional;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NonBlankText;
import ru.akvine.zond.rules.support.ReceiverBinding;

import java.util.List;

/** В JUnit 6 строка из одних пробелов тоже может дать пустой getReason(). */
public final class JupiterResult {
    private static final String RESULT = "org.junit.jupiter.api.extension.ConditionEvaluationResult";
    private static final int MAX_DEPTH = 9;
    private int remaining = 48;

    private JupiterResult() {
    }

    public static boolean hasReason(MethodCallExpr read, CallFrame frame) {
        return read.getNameAsString().equals("getReason") && read.getScope().isPresent()
                && LibraryTypes.isType(read.getScope().get(), RESULT)
                && new JupiterResult().supplied(read.getScope().get(), frame, null, 0);
    }

    private boolean supplied(Expression input, CallFrame frame, TypeDeclaration<?> self, int depth) {
        if (input == null || depth >= MAX_DEPTH || --remaining < 0) {
            return false;
        }
        Expression value = Nodes.unwrap(input);
        if (!(value instanceof MethodCallExpr call)) {
            List<Expression> choices = frame.definitions().alternatives(value);
            return !choices.isEmpty() && choices.stream().allMatch(v -> supplied(v, frame, self, depth + 1));
        }
        if (call.getArguments().size() == 1
                && (call.getNameAsString().equals("enabled") || call.getNameAsString().equals("disabled"))
                && LibrarySymbols.qualified(call, RESULT)) {
            return NonBlankText.proven(call.getArgument(0), frame);
        }
        MethodDeclaration declared = CallFrame.declared(call);
        if (declared == null || declared.getParameters().size() != call.getArguments().size()
                || declared.getParameters().stream().anyMatch(parameter -> parameter.isVarArgs())) {
            return false;
        }
        TypeDeclaration<?> receiver = call.getScope().isEmpty() || call.getScope().get().isThisExpr()
                ? self : allocated(call.getScope().get(), frame);
        MethodDeclaration method = CallFrame.fixed(declared) ? declared : ReceiverBinding.select(receiver, declared);
        if (method == null || !LibraryTypes.isType(method.getType(), RESULT)) {
            return false;
        }
        CallFrame nested = frame.enter(call, method);
        boolean returned = false;
        for (ReturnStmt exit : method.findAll(ReturnStmt.class)) {
            if (Nodes.isInNestedScope(exit, method) || !nested.facts().reachable(exit, method)) {
                continue;
            }
            if (!supplied(exit.getExpression().orElse(null), nested, receiver, depth + 1)) {
                return false;
            }
            returned = true;
        }
        return returned;
    }

    private static TypeDeclaration<?> allocated(Expression scope, CallFrame frame) {
        Expression source = frame.definitions().source(scope);
        if (!(source instanceof ObjectCreationExpr)) {
            List<Expression> definitions = frame.definitions().alternatives(source);
            if (definitions.size() != 1) {
                return null;
            }
            source = Nodes.unwrap(definitions.getFirst());
        }
        if (source instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty()) {
            return ProjectDeclarations.of(creation).writtenType(creation.getType()).orElse(null);
        }
        return null;
    }
}
