package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.flow.ArrayContents;

import java.util.List;

/** Различает один массив как объект и передачу его содержимого через varargs. */
public record FactoryInputs(List<Expression> values, boolean spread, String component) {
    public static final int LIMIT = 1024;

    public static FactoryInputs arguments(MethodCallExpr factory) {
        return arguments(factory, factory);
    }

    public static FactoryInputs arguments(MethodCallExpr factory, Expression observation) {
        if (factory.getArguments().size() == 1) {
            FactoryInputs array = array(factory.getArgument(0), factory, observation);
            if (array != null) {
                return array;
            }
        }
        return new FactoryInputs(factory.getArguments(), false, "");
    }

    /** Для Arrays.stream аргумент всегда передаётся поэлементно, включая примитивные массивы. */
    public static FactoryInputs array(Expression input, MethodCallExpr varargs, Expression observation) {
        return array(input, varargs, observation, null);
    }

    public static FactoryInputs array(Expression input, MethodCallExpr varargs, Expression observation,
                                      Expression callback) {
        return new ArraySources(input).read(input, varargs, observation, callback, 0);
    }

    /** В объявлении Object... у параметра JavaParser хранит тип элемента, а не массива. */
    public static boolean referenceArray(Expression value) {
        return ArrayContents.referenceArray(declaredType(value));
    }

    public static String declaredType(Expression value) {
        Expression current = Nodes.unwrap(value);
        while (current instanceof MethodCallExpr call && call.getNameAsString().equals("clone")
                && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            current = Nodes.unwrap(call.getScope().get());
        }
        if (current instanceof ArrayCreationExpr creation) {
            return ArrayContents.type(creation);
        }
        if (current.isCastExpr()) {
            return current.asCastExpr().getType().asString();
        }
        if (current.isNameExpr() && LocalTypes.findDeclaration(current).orElse(null) instanceof Parameter parameter
                && parameter.isVarArgs()) {
            return parameter.getTypeAsString() + "[]";
        }
        return LocalTypes.typeOf(current).orElse("");
    }

    public Object key(int position) {
        Object value = KeyConstants.value(values.get(position));
        return convert(value, component);
    }

    public static Object convert(Object value, String type) {
        if (!ConstantArithmetic.numeric(value)) {
            return value;
        }
        return switch (type) {
            case "Byte", "java.lang.Byte" -> ConstantArithmetic.convert("byte", value);
            case "Short", "java.lang.Short" -> ConstantArithmetic.convert("short", value);
            case "Character", "java.lang.Character" -> ConstantArithmetic.convert("char", value);
            default -> ConstantArithmetic.convert(type, value);
        };
    }
}
