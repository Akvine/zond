package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import ru.akvine.zond.rules.flow.ArrayContents;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** Источник локального массива и момент копирования. Дальнейшие записи в оригинал не меняют копию. */
public final class ArraySources {
    private static final int LIMIT = 12;
    private static final int MAX_SOURCES = 48;
    private final Expression input;
    private final Map<Parameter, FactoryInputs> parameters;
    public final Function<Expression, Optional<Boolean>> condition;
    private LocalDefinitions definitions;
    private int remaining = MAX_SOURCES;

    public ArraySources(Expression input) {
        this(input, Map.of(), ConstantValues::condition);
    }

    public ArraySources(Expression input, Map<Parameter, FactoryInputs> parameters,
                        Function<Expression, Optional<Boolean>> condition) {
        this.condition = condition;
        this.input = input;
        this.parameters = parameters;
    }

    public FactoryInputs read(Expression input, MethodCallExpr varargs, Expression observation,
                              Expression callback, int depth) {
        if (depth >= LIMIT || --remaining < 0) {
            return null;
        }
        Expression original = LocalTypes.initialExpression(input);
        if (original.isNameExpr()) {
            if (definitions == null) {
                definitions = new LocalDefinitions(this.input);
            }
            original = definitions.source(original);
        }
        if (!parameters.isEmpty() && original.isNameExpr()
                && LocalTypes.findDeclaration(original).orElse(null) instanceof Parameter parameter
                && parameters.containsKey(parameter)) {
            FactoryInputs source = parameters.get(parameter);
            List<Expression> values = LocalArraySnapshot.parameter(parameter, input, source.values(), observation,
                    this, depth);
            return values == null ? null : new FactoryInputs(values, true, source.component());
        }
        FactoryInputs source = source(original, depth);
        if (source == null) {
            return null;
        }
        String declared = LibraryTypes.declared(input).filter(t -> !t.isVarType())
                .map(t -> t.asString()).orElse(source.component() + "[]");
        if (varargs != null && !ArrayContents.spreads(varargs, declared)) {
            return null;
        }
        List<Expression> snapshot = LocalArraySnapshot.read(input, original, source.values(), observation,
                callback, this, depth);
        return snapshot == null ? null : new FactoryInputs(snapshot, true, source.component());
    }

    public FactoryInputs source(Expression original, int depth) {
        if (original instanceof MethodCallExpr call) {
            return copy(call, depth);
        }
        ArrayInitializerExpr array;
        String type;
        if (original instanceof ArrayCreationExpr created) {
            array = created.getInitializer().orElse(null);
            type = ArrayContents.type(created);
        } else if (original instanceof ArrayInitializerExpr initializer
                && original.getParentNode().orElse(null) instanceof VariableDeclarator variable) {
            array = initializer;
            type = variable.getTypeAsString();
        } else {
            return null;
        }
        List<Expression> cells = LocalArraySnapshot.initialContents(original, array);
        if (!type.endsWith("[]") || cells == null) {
            return null;
        }
        return new FactoryInputs(cells, true, type.substring(0, type.length() - 2));
    }

    /** Источник копии, в том числе когда длина и фактические элементы известны только в вызывающем методе. */
    public static Expression copiedFrom(MethodCallExpr call) {
        String method = call.getNameAsString();
        if (method.equals("clone") && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            Expression scope = call.getScope().orElseThrow();
            return FactoryInputs.declaredType(scope).endsWith("[]") ? scope : null;
        }
        if ((method.equals("copyOfRange") || method.equals("copyOf")) && call.getArguments().size() >= 2
                && LibrarySymbols.on(call, "java.util.Arrays")) {
            return call.getArgument(0);
        }
        return null;
    }

    public FactoryInputs copy(MethodCallExpr call, int depth) {
        String method = call.getNameAsString();
        if (method.equals("clone") && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            return read(call.getScope().orElseThrow(), null, call, null, depth + 1);
        }
        if (method.equals("toArray") && call.getScope().isPresent()) {
            return toArray(call, depth);
        }
        boolean range = method.equals("copyOfRange");
        if (!range && !method.equals("copyOf") || call.getArguments().size() != (range ? 3 : 2)
                || !LibrarySymbols.on(call, "java.util.Arrays")) {
            return null;
        }
        Expression input = call.getArgument(0);
        FactoryInputs original = read(input, null, call, null, depth + 1);
        if (original == null) {
            return null;
        }
        int size = original.values().size();
        int start = range ? position(call.getArgument(1), input, size) : 0;
        int end = position(call.getArgument(range ? 2 : 1), input, size);
        if (start < 0 || start > size || end < start || end > FactoryInputs.LIMIT) {
            return null;
        }
        List<Expression> values = new ArrayList<>(original.values().subList(start, Math.min(end, size)));
        if (end > size && primitive(original.component())) {
            return null;
        }
        for (int i = size; i < end; i++) {
            values.add(new NullLiteralExpr());
        }
        return new FactoryInputs(values, true, original.component());
    }

    public static boolean primitive(String type) {
        return switch (type) {
            case "boolean", "byte", "short", "int", "long", "char", "float", "double" -> true;
            default -> false;
        };
    }

    public static int position(Expression position, Expression input, int size) {
        Long constant = ConstantOperations.number(position);
        if (constant != null && constant >= 0 && constant <= FactoryInputs.LIMIT) {
            return constant.intValue();
        }
        return LocalArraySnapshot.index(position, size, array -> LocalTypes.aliasRoot(input)
                .filter(root -> root == LocalTypes.aliasRoot(array).orElse(null)).isPresent());
    }

    public FactoryInputs toArray(MethodCallExpr call, int depth) {
        Expression receiver = call.getScope().orElseThrow();
        if (!(LocalTypes.initialExpression(receiver) instanceof MethodCallExpr list)) {
            return null;
        }
        boolean immutable = list.getNameAsString().equals("of") && LibrarySymbols.on(list, "java.util.List");
        if (!immutable && !(list.getNameAsString().equals("asList") && LibrarySymbols.on(list, "java.util.Arrays")
                && LocalTypes.isolatedInitializer(list, receiver))) {
            return null;
        }
        String element = "Object";
        if (call.getArguments().size() == 1) {
            Expression arg = Nodes.unwrap(call.getArgument(0));
            if (arg instanceof ArrayCreationExpr created && created.getLevels().size() == 1
                    && created.getLevels().get(0).getDimension().map(ConstantOperations::number)
                    .filter(n -> n == 0L).isPresent()) {
                element = created.getElementType().asString();
            } else if (arg.isMethodReferenceExpr() && arg.asMethodReferenceExpr().getIdentifier().equals("new")
                    && arg.asMethodReferenceExpr().getScope().isTypeExpr()
                    && arg.asMethodReferenceExpr().getScope().asTypeExpr().getType().isArrayType()) {
                element = arg.asMethodReferenceExpr().getScope().asTypeExpr().getType()
                        .asArrayType().getComponentType().asString();
            } else {
                return null;
            }
        } else if (!call.getArguments().isEmpty()) {
            return null;
        }
        List<Expression> values = list.getArguments();
        if (values.size() == 1) {
            Expression value = values.getFirst();
            FactoryInputs spread = read(value, list, immutable ? list : call, null, depth + 1);
            if (spread != null) {
                values = spread.values();
            } else if (FactoryInputs.referenceArray(value)) {
                return null;
            }
        }
        return values.size() > FactoryInputs.LIMIT ? null : new FactoryInputs(new ArrayList<>(values), true, element);
    }
}
