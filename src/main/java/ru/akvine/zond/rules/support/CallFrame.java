package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithArguments;
import ru.akvine.zond.rules.support.text.MatchedText;

/** Изолированные факты и определения локальных переменных для одного вызова. */
public record CallFrame(ArgumentFacts facts, LocalDefinitions definitions, NodeWithArguments<?> call,
                        CallableDeclaration<?> method, CallFrame outer) {
    public CallFrame(Expression input) {
        this(new ArgumentFacts(), new LocalDefinitions(input), null, null, null);
    }

    public CallFrame enter(NodeWithArguments<?> site, CallableDeclaration<?> target) {
        ArgumentFacts arguments = facts.invoke(site.getArguments(), target);
        if (site instanceof MethodCallExpr invocation && target instanceof MethodDeclaration declaration
                && !target.getParameters().isEmpty()) {
            MatchedText.propagate(invocation, declaration, arguments);
        }
        return new CallFrame(arguments, new LocalDefinitions(target, arguments), site, target, this);
    }

    public Expression argument(Parameter parameter) {
        if (call == null || method == null || parameter.isVarArgs() || parameter.getParentNode().orElse(null) != method) {
            return null;
        }
        int index = method.getParameters().indexOf(parameter);
        return index >= 0 && index < call.getArguments().size() ? call.getArgument(index) : null;
    }

    /** Проверяем тело только когда вызов нельзя перенаправить переопределением при выполнении. */
    public static boolean fixed(MethodDeclaration method) {
        return method.getBody().isPresent() && (method.isPrivate() || method.isStatic() || method.isFinal()
                || method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type && type.isFinal()
                || method.getParentNode().orElse(null) instanceof RecordDeclaration);
    }

    public static MethodDeclaration target(MethodCallExpr site) {
        MethodDeclaration method = declared(site);
        if (method != null && !fixed(method)) {
            method = ConcreteReceiver.implementation(site, method);
        }
        return method != null && method.getParameters().size() == site.getArguments().size()
                && method.getParameters().stream().noneMatch(Parameter::isVarArgs) ? method : null;
    }

    /** Тип результата известен и для виртуального метода, тело которого подставлять нельзя. */
    public static MethodDeclaration declared(MethodCallExpr site) {
        MethodDeclaration method = Types.declaration(site).orElse(null);
        if (method == null) {
            TypeDeclaration<?> owner;
            Expression scope = site.getScope().orElse(null);
            if (scope == null || scope.isThisExpr()) {
                owner = site.findAncestor(TypeDeclaration.class).orElse(null);
            } else {
                owner = ConcreteReceiver.owner(scope).orElse(null);
            }
            if (owner != null) {
                method = MethodCalls.findCallee(site, owner).orElse(null);
            }
        }
        return method;
    }

    @Override
    public String toString() {
        return "CallFrame[bound=" + (call != null) + "]";
    }
}
