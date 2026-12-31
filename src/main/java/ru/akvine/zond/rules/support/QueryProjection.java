package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;

import java.util.Set;

/** После преобразования в объект другого сервиса условие над результатом нельзя приписывать исходным строкам. */
public final class QueryProjection {
    private static final Set<String> UNBOX = Set.of("intValue", "longValue", "floatValue", "doubleValue",
            "shortValue", "byteValue", "booleanValue");

    private QueryProjection() {
    }

    public static boolean mapsRow(MethodCallExpr stage) {
        if (!stage.getNameAsString().startsWith("map")) {
            return true;
        }
        if (stage.getArguments().size() != 1) {
            return false;
        }
        Expression mapper = LocalTypes.initialExpression(stage.getArgument(0));
        if (mapper instanceof MethodReferenceExpr reference) {
            return MethodReferences.receiverName(reference).isEmpty()
                    && simpleProperty(reference.getIdentifier());
        }
        if (!(mapper instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return false;
        }
        Expression value = lambda.getExpressionBody().map(Nodes::unwrap).orElse(null);
        for (int step = 0; step < 8 && value != null; step++) {
            if (value.isNameExpr()) {
                return LocalTypes.findDeclaration(value).orElse(null) == lambda.getParameter(0);
            }
            if (value.isCastExpr()) {
                value = Nodes.unwrap(value.asCastExpr().getExpression());
            } else if (value instanceof FieldAccessExpr field) {
                value = Nodes.unwrap(field.getScope());
            } else if (value instanceof MethodCallExpr call && call.getArguments().isEmpty()
                    && simpleProperty(call.getNameAsString())) {
                value = call.getScope().map(Nodes::unwrap).orElse(null);
            } else {
                return false;
            }
        }
        return false;
    }

    public static boolean simpleProperty(String name) {
        return name.length() > 3 && name.startsWith("get") && Character.isUpperCase(name.charAt(3))
                || name.length() > 2 && name.startsWith("is") && Character.isUpperCase(name.charAt(2))
                || UNBOX.contains(name)
                || !name.isEmpty() && Character.isLowerCase(name.charAt(0))
                && name.chars().noneMatch(Character::isUpperCase);
    }

    public static boolean nullCheck(MethodCallExpr stage) {
        if (!stage.getNameAsString().equals("filter") || stage.getArguments().size() != 1) {
            return false;
        }
        Expression test = LocalTypes.initialExpression(stage.getArgument(0));
        if (test instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("nonNull")) {
            return MethodReferences.scopeType(reference).filter("Objects"::equals).isPresent()
                    && LibraryTypes.compatible(reference.getScope(), "Objects", "java.util.Objects");
        }
        return false;
    }
}
