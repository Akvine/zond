package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.ArrayList;
import java.util.List;

/**
 * Тип аргумента, для которого можно проверить преобразования без загрузки байткода приложения.
 * Неизвестный тип и литерал null — разные ситуации. Первый останавливает уточнение перегрузки.
 */
public record InvocationType(Class<?> raw, List<Class<?>> arguments) {
    public static final InvocationType NULL_LITERAL = new InvocationType(void.class, List.of());

    public static InvocationType argument(Expression expression) {
        Expression input = Nodes.unwrap(expression);
        if (input.isNullLiteralExpr()) {
            return NULL_LITERAL;
        }
        if (input.isLiteralExpr()) {
            return plain(StandardOverloads.named(LocalTypes.typeOf(input).orElse("")));
        }
        if (input instanceof ArrayCreationExpr array) {
            return written(array.getElementType(), array.getLevels().size());
        }
        if (input.isCastExpr()) {
            return written(input.asCastExpr().getType(), 0);
        }
        if (input.isObjectCreationExpr()) {
            return written(input.asObjectCreationExpr().getType(), 0);
        }
        if (input.isNameExpr() || input.isFieldAccessExpr()) {
            Node declaration = LocalTypes.findDeclaration(input).orElse(null);
            Type type = LibraryTypes.declarationType(declaration).orElse(null);
            if (type != null && !type.isVarType() && !type.isUnknownType()) {
                return written(type.getElementType(), type.getArrayLevel()
                        + (declaration instanceof Parameter parameter && parameter.isVarArgs() ? 1 : 0));
            }
        }
        if (input.isLambdaExpr() || input.isMethodReferenceExpr() || input.isConditionalExpr()) {
            return null;
        }
        return Types.resolve(input).map(InvocationType::resolved).orElse(null);
    }

    public static InvocationType written(Type element, int dimensions) {
        Class<?> raw = StandardOverloads.asArray(known(element), dimensions);
        if (raw == null) {
            return null;
        }
        if (!(element instanceof ClassOrInterfaceType named) || named.getTypeArguments().isEmpty()) {
            return plain(raw);
        }
        List<Class<?>> arguments = new ArrayList<>();
        for (Type argument : named.getTypeArguments().get()) {
            Class<?> type = known(argument);
            if (type == null || type.getTypeParameters().length > 0) {
                return null;
            }
            arguments.add(type);
        }
        return new InvocationType(raw, List.copyOf(arguments));
    }

    public static Class<?> known(Type type) {
        if (type.isPrimitiveType()) {
            return StandardOverloads.named(type.asString());
        }
        if (!(type instanceof ClassOrInterfaceType named)) {
            return null;
        }
        String name = named.getNameAsString();
        Class<?> standard = StandardOverloads.named(name);
        if (standard == null || standard.isPrimitive()) {
            return null;
        }
        boolean matches = named.getScope().isPresent() ? named.getNameWithScope().equals(standard.getName())
                : LibraryTypes.imported(named, standard.getName(), name);
        return matches ? standard : null;
    }

    public static InvocationType resolved(ResolvedType value) {
        int dimensions = 0;
        while (value.isArray() && dimensions <= 32) {
            value = value.asArrayType().getComponentType();
            dimensions++;
        }
        Class<?> raw = StandardOverloads.asArray(known(value), dimensions);
        if (raw == null || !value.isReferenceType()) {
            return plain(raw);
        }
        List<Class<?>> arguments = new ArrayList<>();
        for (ResolvedType argument : value.asReferenceType().typeParametersValues()) {
            Class<?> type = known(argument);
            if (type == null || type.getTypeParameters().length > 0) {
                return null;
            }
            arguments.add(type);
        }
        return new InvocationType(raw, List.copyOf(arguments));
    }

    public static Class<?> known(ResolvedType type) {
        if (type.isPrimitive()) {
            return StandardOverloads.named(type.describe());
        }
        if (!type.isReferenceType()) {
            return null;
        }
        String name = type.asReferenceType().getQualifiedName();
        Class<?> standard = StandardOverloads.named(name.substring(name.lastIndexOf('.') + 1));
        return standard != null && standard.getName().equals(name) ? standard : null;
    }

    public static InvocationType plain(Class<?> type) {
        return type == null ? null : new InvocationType(type, List.of());
    }

    public InvocationType component() {
        return new InvocationType(raw.componentType(), arguments);
    }

    public boolean accepts(InvocationType argument, boolean boxing) {
        if (argument == NULL_LITERAL) {
            return !raw.isPrimitive();
        }
        if (!arguments.isEmpty() && !arguments.equals(argument.arguments)) {
            return false;
        }
        return StandardOverloads.widens(argument.raw, raw)
                || boxing && StandardOverloads.converts(argument.raw, raw);
    }
}
