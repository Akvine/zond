package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.ProtectedProperties;
import ru.akvine.zond.rules.support.ProtectedProperties.Assigned;
import ru.akvine.zond.rules.support.SecretExposure;
import ru.akvine.zond.rules.support.Secrets;
import ru.akvine.zond.rules.support.StringLiterals;

import java.util.List;
import java.util.Optional;

import static ru.akvine.zond.rules.support.ProtectedProperties.Assigned.PLAIN;
import static ru.akvine.zond.rules.support.ProtectedProperties.Assigned.PROTECTED;
import static ru.akvine.zond.rules.support.ProtectedProperties.Assigned.UNKNOWN;

/** Для снятия предупреждения каждое ненулевое значение должно пройти защитное преобразование. */
public final class ProtectionProof {
    private static final int MAX_DEPTH = 10;
    private static final int MAX_CALLS = 4;
    private int remaining = 64;

    public Assigned classify(Expression input) {
        return classify(input, null, 0, 0);
    }

    public Assigned classify(Expression input, CallFrame frame, int depth, int calls) {
        if (depth > MAX_DEPTH || remaining-- <= 0) {
            return PLAIN;
        }
        Expression value = ProtectedProperties.assignedValue(input);
        if (value.isNullLiteralExpr()) {
            return UNKNOWN;
        }
        if (value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()) {
            return StringLiterals.textOf(value).map(DiagnosticSources::literal)
                    .filter(PrivateValue::safe).isPresent() ? PROTECTED : PLAIN;
        }
        if (value.isCastExpr()) {
            return classify(value.asCastExpr().getExpression(), frame, depth + 1, calls);
        }
        if (value instanceof ConditionalExpr choice) {
            CallFrame context = frame != null ? frame : new CallFrame(choice);
            Optional<Boolean> condition = context.facts().condition(choice.getCondition());
            if (condition.isPresent()) {
                return classify(condition.get() ? choice.getThenExpr() : choice.getElseExpr(), context, depth + 1, calls);
            }
            return combine(classify(choice.getThenExpr(), context, depth + 1, calls),
                    classify(choice.getElseExpr(), context, depth + 1, calls));
        }
        if (value.isNameExpr() && frame != null
                && LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter) {
            Expression argument = frame.argument(parameter);
            if (argument != null) {
                return classify(argument, frame.outer(), depth + 1, calls);
            }
        }
        if (value instanceof MethodCallExpr call) {
            if (requireNonNull(call)) {
                return classify(call.getArgument(0), frame, depth + 1, calls);
            }
            MethodDeclaration method = target(call);
            if (method != null) {
                if (calls >= MAX_CALLS || !CallFrame.fixed(method)) {
                    return PLAIN;
                }
                CallFrame context = frame != null ? frame : new CallFrame(call);
                return returned(method, context.enter(call, method), depth + 1, calls + 1);
            }
            if (SecretExposure.isProtectingCall(call)) {
                return PROTECTED;
            }
        }
        return Secrets.isProtectedName(MethodCalls.receiverName(value)) ? PROTECTED : PLAIN;
    }

    public Assigned returned(MethodDeclaration method, CallFrame frame, int depth, int calls) {
        Assigned result = UNKNOWN;
        boolean reachable = false;
        for (Expression value : DiagnosticMethods.returns(method)) {
            if (frame.facts().reachable(value, method)) {
                reachable = true;
                result = combine(result, classify(value, frame, depth, calls));
                if (result == PLAIN) {
                    return PLAIN;
                }
            }
        }
        return reachable ? result : PLAIN;
    }

    public static boolean requireNonNull(MethodCallExpr method) {
        return method.getNameAsString().equals("requireNonNull") && !method.getArguments().isEmpty()
                && LibrarySymbols.on(method, "java.util.Objects");
    }

    public static Assigned combine(Assigned left, Assigned right) {
        if (left == PLAIN || right == PLAIN) {
            return PLAIN;
        }
        return left == PROTECTED || right == PROTECTED ? PROTECTED : UNKNOWN;
    }

    public static MethodDeclaration target(MethodCallExpr site) {
        MethodDeclaration method = CallFrame.declared(site);
        if (method != null || site.getScope().isPresent()) {
            return method;
        }
        // Вложенный класс может вызывать статический метод лексического владельца.
        for (Node node = site; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof TypeDeclaration<?> owner) {
                List<MethodDeclaration> overloads = DeclaredMembers.of(owner).methods(site.getNameAsString());
                if (!overloads.isEmpty()) {
                    return MethodCalls.findCallee(site, overloads).orElse(null);
                }
            }
        }
        return null;
    }
}
