package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** getMethod и MethodType используют точную сигнатуру после стирания, без автоматической упаковки. */
public record ReflectionSignature(List<ErasedParameter> parameters) {
    private static final String METHOD_TYPE = "java.lang.invoke.MethodType";
    private static final Map<String, String> PRIMITIVE = Map.of("Integer", "int", "Character", "char",
            "Byte", "byte", "Boolean", "boolean", "Short", "short", "Long", "long", "Float", "float",
            "Double", "double", "Void", "void");

    public boolean matches(MethodDeclaration method) {
        if (parameters.size() != method.getParameters().size()) {
            return false;
        }
        for (int i = 0; i < parameters.size(); i++) {
            if (!parameters.get(i).compatible(method.getParameter(i))) {
                return false;
            }
        }
        return true;
    }

    public static ReflectionSignature methodType(Expression argument) {
        Expression value = ConstantOperations.stableSource(argument);
        if (!(value instanceof MethodCallExpr call) || !call.getNameAsString().equals("methodType")
                || !LibrarySymbols.on(call, METHOD_TYPE) || call.getArguments().isEmpty()) {
            return null;
        }
        return from(call, 1);
    }

    public static ReflectionSignature from(MethodCallExpr call, int start) {
        List<ErasedParameter> tokens = new ArrayList<>();
        for (int i = start; i < call.getArguments().size(); i++) {
            Expression written = call.getArgument(i);
            Expression value = ConstantOperations.stableSource(written);
            if (value.isArrayCreationExpr()) {
                value = value.asArrayCreationExpr().getInitializer().orElse(null);
            }
            if (value instanceof ArrayInitializerExpr array) {
                if (!LocalTypes.isolatedInitializer(array, written)) {
                    return null;
                }
                for (Expression item : array.getValues()) {
                    if (!add(tokens, ConstantOperations.stableSource(item))) {
                        return null;
                    }
                }
            } else if (!add(tokens, value)) {
                return null;
            }
        }
        return new ReflectionSignature(List.copyOf(tokens));
    }

    public static boolean add(List<ErasedParameter> tokens, Expression value) {
        ErasedParameter type = classToken(value);
        return type != null && tokens.add(type);
    }

    public static ErasedParameter classToken(Expression value) {
        if (value instanceof ClassExpr literal) {
            return ErasedParameter.of(literal.getType(), false);
        }
        if (value instanceof FieldAccessExpr access && access.getNameAsString().equals("TYPE")) {
            String scope = access.getScope().toString();
            String simple = scope.startsWith("java.lang.") ? scope.substring("java.lang.".length()) : scope;
            String name = PRIMITIVE.get(simple);
            if (name != null && LibrarySymbols.constantOwner(value, "java.lang." + simple)) {
                return new ErasedParameter(name, "", 0);
            }
        }
        return null;
    }
}
