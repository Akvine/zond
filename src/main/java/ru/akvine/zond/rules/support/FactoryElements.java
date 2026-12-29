package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;

import java.util.Optional;

/** Выводит тип элементов JDK-фабрик без исполнения кода. Смешанные типы оставляем решателю Java. */
public final class FactoryElements {
    private static final int MAX_NESTING = 6;
    private static final int MAX_INPUTS = 16;

    private FactoryElements() {
    }

    public static Optional<Type> of(Expression source, int depth) {
        if (depth >= MAX_NESTING || !(source instanceof MethodCallExpr call) || !factory(call)) {
            return Optional.empty();
        }
        if (call.getTypeArguments().isPresent()) {
            return call.getTypeArguments().orElseThrow().getFirst().filter(type -> !ElementTypes.isTypeVariable(type));
        }
        if (call.getArguments().isEmpty() || call.getArguments().size() > MAX_INPUTS) {
            return Optional.empty();
        }
        boolean array = call.getNameAsString().equals("stream");
        boolean spread = array || call.getArguments().size() == 1 && !LibrarySymbols.on(call, "java.util.Optional")
                && !call.getNameAsString().equals("ofNullable") && !call.getNameAsString().startsWith("singleton");
        Type result = null;
        for (Expression input : call.getArguments()) {
            Type current = type(Nodes.unwrap(input), spread, call.getArguments().size() == 1, depth).orElse(null);
            if (current == null || ElementTypes.isTypeVariable(current)
                    || result != null && !result.equals(current)) {
                return Optional.empty();
            }
            result = current;
            if (array) {
                break;
            }
        }
        return Optional.ofNullable(result);
    }

    public static boolean factory(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "of" -> LibrarySymbols.on(call, "java.util.stream.Stream") || LibrarySymbols.on(call, "java.util.List")
                    || LibrarySymbols.on(call, "java.util.Set") || LibrarySymbols.on(call, "java.util.Optional");
            case "empty", "ofNullable" -> LibrarySymbols.on(call, "java.util.stream.Stream")
                    || LibrarySymbols.on(call, "java.util.Optional");
            case "stream", "asList" -> LibrarySymbols.on(call, "java.util.Arrays");
            case "singleton", "singletonList" -> LibrarySymbols.on(call, "java.util.Collections");
            default -> false;
        };
    }

    public static Optional<Type> type(Expression input, boolean spread, boolean single, int depth) {
        if (input.isObjectCreationExpr()) {
            return Optional.of(input.asObjectCreationExpr().getType());
        }
        if (input.isArrayCreationExpr()) {
            if (spread && input.asArrayCreationExpr().getLevels().size() == 1) {
                return Optional.of(input.asArrayCreationExpr().getElementType()).filter(Type::isReferenceType);
            }
            return Optional.empty();
        }
        Type written = null;
        if (input.isCastExpr()) {
            written = input.asCastExpr().getType();
        } else {
            Node declaration = LocalTypes.findDeclaration(input).orElse(null);
            if (declaration instanceof Parameter parameter) {
                if (parameter.getType().isUnknownType()) {
                    // Один шаг наружу, например Stream.of(x).map(y -> ...) внутри items.forEach(x -> ...).
                    return single ? ElementTypes.of(parameter, depth + 1).filter(type -> !spread || !type.isArrayType())
                            : Optional.empty();
                }
                if (!parameter.isVarArgs() || spread) {
                    written = parameter.getType();
                }
            } else if (declaration instanceof VariableDeclarator variable) {
                written = variable.getType();
            }
        }
        if (written == null || written.isVarType() || !written.isReferenceType()) {
            return Optional.empty();
        }
        if (spread && written.isArrayType()) {
            return Optional.of(written.asArrayType().getComponentType()).filter(Type::isReferenceType);
        }
        return Optional.of(written);
    }
}
