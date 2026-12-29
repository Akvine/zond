package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** Фактические значения передаваемых массивов и шаблон сообщения для одного вызова. */
public record MessageArguments(Map<Parameter, FactoryInputs> arrays,
                               Function<Expression, Optional<Object>> constants,
                               Function<Expression, Optional<Boolean>> decisions) {
    public MessageArguments(Map<Parameter, FactoryInputs> arrays, Function<Expression, Optional<Object>> constants) {
        this(arrays, constants, expression -> constants.apply(expression).filter(Boolean.class::isInstance)
                .map(Boolean.class::cast));
    }

    public static final MessageArguments LOCAL = new MessageArguments(Map.of(), ConstantValues::evaluate);

    public Optional<String> template(Expression message) {
        if (message == null) {
            return Optional.empty();
        }
        return StringLiterals.textOf(message)
                .or(() -> constants.apply(message).filter(String.class::isInstance).map(String.class::cast));
    }

    public Optional<Boolean> condition(Expression expression) {
        return decisions.apply(expression);
    }

    /** Массив varargs раскрывается только когда он единственный аргумент после шаблона. */
    public boolean collect(List<Expression> inputs, int from, List<Expression> target) {
        if (from >= inputs.size()) {
            return false;
        }
        if (from + 1 == inputs.size()) {
            Expression original = Nodes.unwrap(inputs.get(from));
            if (!FactoryInputs.referenceArray(original)) {
                target.add(original);
                return false;
            }
            FactoryInputs array = snapshot(original);
            if (array != null) {
                target.addAll(array.values());
                return false;
            }
            target.add(original);
            return true;
        }
        target.addAll(inputs.subList(from, inputs.size()));
        return false;
    }

    /** Проверяем тип до снятия cast. Вызов с (Object) array использует один аргумент. */
    public FactoryInputs snapshot(Expression original) {
        Expression reference = original;
        while (reference.isCastExpr()) {
            reference = Nodes.unwrap(reference.asCastExpr().getExpression());
        }
        Expression call = original.getParentNode().filter(Expression.class::isInstance)
                .map(Expression.class::cast).orElse(original);
        return new ArraySources(reference, arrays, this::condition).read(reference, null, call, null, 0);
    }

    /** Для фиксированного параметра массив передают по ссылке. Для varargs компилятор может создать новый. */
    public FactoryInputs parameter(MethodCallExpr call, Parameter parameter, int index) {
        List<Expression> args = call.getArguments();
        if (index + 1 == args.size()) {
            Expression value = Nodes.unwrap(args.get(index));
            if (!parameter.isVarArgs() || FactoryInputs.referenceArray(value)) {
                return snapshot(value);
            }
        }
        if (!parameter.isVarArgs() || args.size() - index > FactoryInputs.LIMIT) {
            return null;
        }
        return new FactoryInputs(args.subList(index, args.size()), true, parameter.getTypeAsString());
    }

    /** Внутри метода конкретный индекс можно проверить только при известном состоянии на этом чтении. */
    public Expression element(Expression array, Expression index) {
        Long position = ConstantOperations.number(index);
        if (position == null || position < 0 || position >= FactoryInputs.LIMIT) {
            return null;
        }
        FactoryInputs source = snapshot(Nodes.unwrap(array));
        if (source == null || position >= source.values().size()) {
            return null;
        }
        return source.values().get(position.intValue());
    }
}
