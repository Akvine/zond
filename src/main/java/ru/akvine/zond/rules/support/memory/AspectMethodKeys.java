package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Ключом служит метод точки соединения аспекта, а не произвольное значение из сообщения. */
public final class AspectMethodKeys {
    private static final String SIGNATURE = "org.aspectj.lang.reflect.MethodSignature";
    private static final Set<String> ADVICE = Set.of("Before", "After", "Around", "AfterReturning", "AfterThrowing");

    private AspectMethodKeys() {
    }

    public static boolean fixed(ClassOrInterfaceDeclaration owner, Expression key) {
        return Annotations.has(owner, "Aspect")
                && LibraryTypes.imported(owner, "org.aspectj.lang.annotation.Aspect", "Aspect")
                && origin(owner, key, 3);
    }

    private static boolean origin(ClassOrInterfaceDeclaration owner, Expression key, int depth) {
        if (depth == 0) {
            return false;
        }
        Expression source = LocalTypes.initialExpression(key);
        if (source instanceof MethodCallExpr read && read.getNameAsString().equals("getMethod")
                && read.getArguments().isEmpty() && read.getScope().isPresent()) {
            return signature(read.getScope().get());
        }
        if (!(LocalTypes.findDeclaration(source).orElse(null) instanceof Parameter parameter)
                || !LibraryTypes.isType(parameter.getType(), "java.lang.reflect.Method")
                || ConstantValues.isReassigned(parameter)
                || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || !method.isPrivate() || method.getParentNode().orElse(null) != owner) {
            return false;
        }
        String name = method.getNameAsString();
        int slot = method.getParameters().indexOf(parameter);
        if (owner.getMethodsByName(name).size() != 1
                || owner.findFirst(MethodReferenceExpr.class, ref -> ref.getIdentifier().equals(name)).isPresent()) {
            return false;
        }
        boolean found = false;
        for (MethodCallExpr call : owner.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals(name)) {
                continue;
            }
            if (call.getArguments().size() != method.getParameters().size()
                    || !origin(owner, call.getArgument(slot), depth - 1)) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private static boolean signature(Expression value) {
        Expression definition = LocalTypes.initialExpression(value);
        if (!(definition instanceof CastExpr cast) || !LibraryTypes.isType(cast.getType(), SIGNATURE)
                || !(Nodes.unwrap(cast.getExpression()) instanceof MethodCallExpr read)
                || !read.getNameAsString().equals("getSignature") || !read.getArguments().isEmpty()
                || read.getScope().isEmpty()) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(LocalTypes.initialExpression(read.getScope().get())).orElse(null);
        return declared instanceof Parameter point && !ConstantValues.isReassigned(point)
                && (LibraryTypes.isType(point.getType(), "org.aspectj.lang.JoinPoint")
                || LibraryTypes.isType(point.getType(), "org.aspectj.lang.ProceedingJoinPoint"))
                && point.getParentNode().orElse(null) instanceof MethodDeclaration advice
                && Annotations.hasAny(advice, ADVICE);
    }
}
