package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.Set;

/** Восстанавливает вызов проверяемого объекта в прямой, обратной и BDD-формах Mockito. */
public record MockitoCall(Expression receiver, MethodCallExpr method, MethodCallExpr arrangement,
                          MethodCallExpr answer, boolean eager) {
    private static final Set<String> SETUP = Set.of("when", "given", "verify", "then");
    private static final Set<String> ANSWERS = Set.of("doReturn", "doNothing", "doThrow", "doAnswer",
            "doCallRealMethod", "willReturn", "willThrow", "willDoNothing", "willAnswer", "willCallRealMethod");

    public static MockitoCall parse(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (!SETUP.contains(name) || call.getArguments().isEmpty()) {
            return null;
        }
        if (name.equals("verify") || name.equals("then")) {
            if (!MockitoSymbols.api(call)) {
                return null;
            }
            MethodCallExpr target = outer(call);
            if (name.equals("then")) {
                if (target == null || !target.getNameAsString().equals("should")) {
                    return null;
                }
                call = target;
                target = outer(call);
            }
            if (target == null) {
                return null;
            }
            MethodCallExpr verifier = name.equals("then") ? call.getScope().orElseThrow().asMethodCallExpr() : call;
            return new MockitoCall(verifier.getArgument(0), target, call, null, false);
        }
        if (call.getArguments().size() != 1) {
            return null;
        }
        if (call.getScope().orElse(null) instanceof MethodCallExpr stubber) {
            MethodCallExpr target = outer(call);
            if (target != null && ANSWERS.contains(stubber.getNameAsString()) && MockitoSymbols.api(stubber)) {
                return new MockitoCall(call.getArgument(0), target, call, stubber, false);
            }
            return null;
        }
        Expression subject = Nodes.unwrap(call.getArgument(0));
        if (subject instanceof MethodCallExpr target && target.getScope().isPresent() && MockitoSymbols.api(call)) {
            return new MockitoCall(target.getScope().get(), target, call, outer(call), true);
        }
        return null;
    }

    private static MethodCallExpr outer(MethodCallExpr call) {
        Node node = call.getParentNode().orElse(null);
        return node instanceof MethodCallExpr parent && parent.getScope().orElse(null) == call ? parent : null;
    }

    public MethodDeclaration signature() {
        MethodDeclaration solved = Types.declaration(method).orElse(null);
        if (solved != null) {
            return solved;
        }
        TypeDeclaration<?> owner = LocalTypes.typeOf(receiver)
                .flatMap(name -> ProjectDeclarations.of(receiver).find(name, receiver)).orElse(null);
        if (owner == null) {
            return null;
        }
        MethodDeclaration result = MethodCalls.findCallee(method, owner).orElse(null);
        if (result != null || !owner.getMethodsByName(method.getNameAsString()).isEmpty()) {
            return result;
        }
        for (TypeDeclaration<?> parent : ProjectDeclarations.of(owner).ancestors(owner)) {
            MethodDeclaration inherited = MethodCalls.findCallee(method, parent).orElse(null);
            if (inherited != null) {
                if (result != null) {
                    return null;
                }
                result = inherited;
            }
        }
        return result;
    }
}
