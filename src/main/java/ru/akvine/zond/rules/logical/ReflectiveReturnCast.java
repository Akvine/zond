package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Связывает проверенный тип результата с вызовом того же Method или KFunction. */
public record ReflectiveReturnCast(Node callable, boolean kotlin) {
    private static final Set<String> PRESERVING = Set.of("filter", "onErrorMap", "doOnNext", "doOnError", "hide");
    private static final Set<String> MAPPERS = Set.of("map", "flatMap", "flatMapMany");

    public static boolean checked(CastExpr cast) {
        Expression input = LocalTypes.initialExpression(cast.getExpression());
        if (input.isNameExpr() && LocalTypes.findDeclaration(input).orElse(null) instanceof Parameter element
                && element.getParentNode().orElse(null) instanceof LambdaExpr lambda) {
            input = coroutineResult(lambda, element);
        }
        if (!(input instanceof MethodCallExpr call)) {
            return false;
        }
        ReflectiveReturnCast source = invocation(call);
        return source != null && Guards.guardedByBranch(cast,
                (test, truth) -> source.compatible(test, truth, cast.getType()));
    }

    private static ReflectiveReturnCast invocation(MethodCallExpr call) {
        if (call.getNameAsString().equals("invoke") && call.getScope().isPresent()) {
            Expression method = call.getScope().get();
            Node reference = stable(method);
            if (reference != null && LibraryTypes.isType(method, "java.lang.reflect.Method")) {
                return new ReflectiveReturnCast(reference, false);
            }
        }
        if (call.getNameAsString().equals("callSuspendBy") && call.getArguments().size() == 3
                && LibrarySymbols.qualified(call, "kotlin.reflect.full.KCallables")) {
            Expression function = call.getArgument(0);
            Node reference = stable(function);
            if (reference != null && (LibraryTypes.isType(function, "kotlin.reflect.KFunction")
                    || LibraryTypes.isType(function, "kotlin.reflect.KCallable"))) {
                return new ReflectiveReturnCast(reference, true);
            }
        }
        return null;
    }

    private static Node stable(Expression reference) {
        Node root = LocalTypes.aliasRoot(reference).orElse(null);
        if (root instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            return field.isStatic() && field.isFinal() ? variable : null;
        }
        return (root instanceof VariableDeclarator || root instanceof Parameter) && !ConstantValues.isReassigned(root)
                ? root : null;
    }

    private boolean compatible(Expression test, boolean truth, Type target) {
        if (kotlin) {
            return truth && test instanceof MethodCallExpr check && check.getNameAsString().equals("isSubtypeOf")
                    && check.getArguments().size() == 2 && LibrarySymbols.qualified(check, "kotlin.reflect.full.KTypes")
                    && returnType(check.getArgument(0)) && projection(check.getArgument(1), target);
        }
        if (test instanceof BinaryExpr binary && binary.getOperator() == (truth
                ? BinaryExpr.Operator.EQUALS : BinaryExpr.Operator.NOT_EQUALS)) {
            return returnType(binary.getLeft()) && literal(binary.getRight(), target)
                    || returnType(binary.getRight()) && literal(binary.getLeft(), target);
        }
        return truth && test instanceof MethodCallExpr check && check.getNameAsString().equals("isAssignableFrom")
                && check.getArguments().size() == 1 && returnType(check.getArgument(0))
                && check.getScope().filter(scope -> literal(scope, target)).isPresent();
    }

    private boolean returnType(Expression value) {
        return LocalTypes.initialExpression(value) instanceof MethodCallExpr read
                && read.getNameAsString().equals("getReturnType") && read.getArguments().isEmpty()
                && read.getScope().filter(reference -> stable(reference) == callable).isPresent();
    }

    private static boolean literal(Expression value, Type target) {
        return Nodes.unwrap(value) instanceof ClassExpr literal && literal.getType().isClassOrInterfaceType()
                && target.isClassOrInterfaceType() && LibraryTypes.qualifiedName(literal.getType().asClassOrInterfaceType())
                .equals(LibraryTypes.qualifiedName(target.asClassOrInterfaceType()));
    }

    private static boolean projection(Expression type, Type target) {
        Expression projection = LocalTypes.initialExpression(type);
        if (stable(projection) instanceof VariableDeclarator field
                && field.getParentNode().orElse(null) instanceof FieldDeclaration) {
            projection = field.getInitializer().map(Nodes::unwrap).orElse(projection);
        }
        return projection instanceof MethodCallExpr star && star.getNameAsString().equals("getStarProjectedType")
                && star.getArguments().size() == 1 && LibrarySymbols.qualified(star, "kotlin.reflect.full.KClassifiers")
                && Nodes.unwrap(star.getArgument(0)) instanceof MethodCallExpr mapping
                && mapping.getNameAsString().equals("getKotlinClass") && mapping.getArguments().size() == 1
                && LibrarySymbols.qualified(mapping, "kotlin.jvm.JvmClassMappingKt")
                && literal(mapping.getArgument(0), target);
    }

    /** Не пересекаем преобразования, способные заменить элемент или подставить другой результат. */
    private static Expression coroutineResult(LambdaExpr lambda, Parameter element) {
        if (!(lambda.getParentNode().orElse(null) instanceof MethodCallExpr map)
                || !MAPPERS.contains(map.getNameAsString()) || map.getScope().isEmpty()
                || map.getArguments().size() != 1 || map.getArgument(0) != lambda
                || lambda.getParameters().size() != 1 || ConstantValues.isReassigned(element)) {
            return null;
        }
        Expression current = map.getScope().get();
        for (int step = 0; step < 8; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr call)) {
                return null;
            }
            if (call.getNameAsString().equals("mono") && call.getArguments().size() == 2
                    && LibrarySymbols.qualified(call, "kotlinx.coroutines.reactor.MonoKt")
                    && call.getArgument(1) instanceof LambdaExpr body) {
                if (body.getExpressionBody().isPresent()) {
                    return Nodes.unwrap(body.getExpressionBody().orElseThrow());
                }
                List<ReturnStmt> returns = body.getBody().findAll(ReturnStmt.class);
                if (returns.size() == 1 && returns.getFirst().getParentNode().orElse(null) == body.getBody()) {
                    return returns.getFirst().getExpression().map(Nodes::unwrap).orElse(null);
                }
                return null;
            }
            if (!PRESERVING.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
                return null;
            }
            current = call.getScope().get();
        }
        return null;
    }
}
