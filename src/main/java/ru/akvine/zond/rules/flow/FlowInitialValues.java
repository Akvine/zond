package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.DoubleLiteralExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LiteralExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.THIS;
import static ru.akvine.zond.rules.flow.FlowObservations.learnSize;

/** Начальные значения полей, аргументов и литералов с учётом Bean Validation. */
public final class FlowInitialValues {
    private FlowInitialValues() {}

    private static final Set<String> NULLABLE_ANNOTATIONS = Set.of("Nullable", "CheckForNull");
    public static final Set<String> INTEGRAL_TYPES = Set.of("int", "long", "short", "byte", "char");
    public static final String BOOLEAN_TYPE = "boolean";
    private static final Set<String> NON_NULL_ANNOTATIONS = Set.of("NonNull", "Nonnull");

    // Поля объявившего метод класса. Поля volatile не отслеживаются: их меняют другие потоки
    public static FlowFields describeFields(TypeDeclaration<?> owner) {
        List<FlowFields.Field> fields = new ArrayList<>();
        if (owner instanceof RecordDeclaration record) {
            for (Parameter component : record.getParameters()) {
                Type type = component.getType();
                boolean array = component.isVarArgs();
                FlowValue value = array ? FlowValue.unknown() : typedUnknown(type);
                if (!type.isPrimitiveType() && hasAnnotation(component.getAnnotations(), NULLABLE_ANNOTATIONS)) {
                    value = FlowValue.maybeNull("компонент записи помечен @Nullable", component);
                }
                fields.add(new FlowFields.Field(THIS + component.getNameAsString(),
                        declaredType(type) + (array ? "[]" : ""), type.isPrimitiveType() && !array, value, false, null));
            }
        }
        for (BodyDeclaration<?> member : owner.getMembers()) {
            if (!(member instanceof FieldDeclaration field) || field.isVolatile()) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                Type type = variable.getType();
                Expression initializer = variable.getInitializer().orElse(null);
                boolean createsOwner = field.isStatic()
                        && initializer instanceof ObjectCreationExpr creation
                        && creation.getType().getNameAsString().equals(owner.getNameAsString());
                Sequence fixed = field.isFinal() && !type.isPrimitiveType() ? literalCollection(initializer) : null;
                fields.add(new FlowFields.Field(
                        THIS + variable.getNameAsString(),
                        declaredType(type),
                        type.isPrimitiveType(),
                        fieldValue(field, variable),
                        createsOwner,
                        fixed));
            }
        }
        return fields.isEmpty() ? FlowFields.EMPTY : new FlowFields(fields);
    }

    private static FlowValue fieldValue(FieldDeclaration field, VariableDeclarator variable) {
        FlowValue typed = typedUnknown(variable.getType());
        if (typed.numeric() || typed.fp() != null) {
            return typed;
        }
        if (hasAnnotation(field.getAnnotations(), NULLABLE_ANNOTATIONS)) {
            return FlowValue.maybeNull("поле помечено @Nullable", variable);
        }
        boolean nonNull = hasAnnotation(field.getAnnotations(), NON_NULL_ANNOTATIONS);
        if (field.isFinal() && variable.getInitializer().orElse(null) instanceof StringLiteralExpr literal) {
            return FlowValue.notNull("поле задано строковым литералом", literal);
        }
        if (field.isFinal() && variable.getType().isArrayType()) {
            long length = initialArrayLength(variable.getInitializer().orElse(null));
            if (length >= 0) {
                String reason = nonNull ? "поле помечено @NonNull" : "поле задано при объявлении";
                return FlowValue.array(length, variable).withReason(reason, variable);
            }
        }
        if (nonNull) {
            return FlowValue.notNull("поле помечено @NonNull", variable);
        }
        // final-поле, заданное при объявлении, другим уже не станет
        boolean isCreated = field.isFinal()
                && variable.getInitializer()
                        .filter(initializer -> initializer.isObjectCreationExpr()
                                || initializer.isArrayCreationExpr()
                                || initializer.isArrayInitializerExpr()
                                || initializer.isLiteralExpr() && !initializer.isNullLiteralExpr())
                        .isPresent();
        return isCreated ? FlowValue.notNull("поле задано при объявлении", variable) : FlowValue.unknown();
    }

    // У многомерного массива здесь известна только длина внешнего измерения.
    private static long initialArrayLength(Expression initializer) {
        if (initializer instanceof ArrayInitializerExpr values) {
            return values.getValues().size();
        }
        if (!(initializer instanceof ArrayCreationExpr creation)) {
            return FlowValue.NO_LENGTH;
        }
        if (creation.getInitializer().isPresent()) {
            return creation.getInitializer().get().getValues().size();
        }
        if (creation.getLevels().isEmpty()
                || !(creation.getLevels().get(0).getDimension().orElse(null) instanceof IntegerLiteralExpr size)) {
            return FlowValue.NO_LENGTH;
        }
        try {
            long length = size.asNumber().longValue();
            return length >= 0 && length <= Integer.MAX_VALUE ? length : FlowValue.NO_LENGTH;
        } catch (IllegalArgumentException malformedLiteral) {
            return FlowValue.NO_LENGTH;
        }
    }

    private static boolean hasAnnotation(NodeList<AnnotationExpr> annotations, Set<String> names) {
        return annotations.stream()
                .anyMatch(annotation -> names.contains(annotation.getName().getIdentifier()));
    }

    public static void validatedInput(
            MethodDeclaration method, Parameter parameter, FlowState state, FlowInterpreter.Host host, boolean validated) {
        String name = parameter.getNameAsString();
        if (validated) {
            IntegralRange size = ValidationBounds.size(parameter);
            if (size != null) {
                FlowValue length = FlowValue.number(size).withReason("ограничение размера Bean Validation", parameter);
                if (parameter.getType().isArrayType()) {
                    state.learn(name + ".length", length, Set.of(name));
                } else if (parameter.getTypeAsString().equals("String")) {
                    state.learn(name + ".length()", length, Set.of(name));
                } else {
                    learnSize(name, length, Set.of(name), state);
                }
            }
        }
        if (!ValidationBounds.cascades(method, parameter, host, validated)) {
            return;
        }
        host.dto(parameter.getTypeAsString()).ifPresent(dto -> {
            for (FieldDeclaration field : dto.getFields()) {
                if (field.isStatic()) {
                    continue;
                }
                for (VariableDeclarator v : field.getVariables()) {
                    String type = v.getTypeAsString();
                    if (INTEGRAL_TYPES.contains(type)) {
                        IntegralRange base = IntegralRange.type(type);
                        IntegralRange range = ValidationBounds.limit(field, base);
                        if (!base.equals(range)) {
                            state.heap.seed(
                                    name,
                                    v.getNameAsString(),
                                    FlowValue.number(range).withReason("поле проверено через @Valid", field));
                        }
                    } else if (ValidationBounds.required(field)) {
                        state.heap.seed(
                                name, v.getNameAsString(), FlowValue.notNull("поле проверено через @Valid", field));
                    }
                }
            }
        });
    }

    public static FlowValue parameterValue(Parameter parameter, int index, boolean validated) {
        String type = parameter.getType().asString();
        if (parameter.isVarArgs()) {
            return FlowValue.unknown();
        }
        if (INTEGRAL_TYPES.contains(type)) {
            IntegralRange range = IntegralRange.type(type);
            return FlowValue.number(validated ? ValidationBounds.limit(parameter, range) : range);
        }
        if (BOOLEAN_TYPE.equals(type)) {
            return FlowValue.bool();
        }
        if (FloatingValue.supports(type)) {
            return FlowValue.floating(FloatingValue.unknown(type));
        }
        if (validated && ValidationBounds.required(parameter)) {
            return FlowValue.notNull("параметр проверяется Bean Validation", parameter);
        }
        if (hasAnnotation(parameter.getAnnotations(), NON_NULL_ANNOTATIONS)) {
            return FlowValue.notNull("параметр помечен @NonNull", parameter);
        }
        boolean isNullable = hasAnnotation(parameter.getAnnotations(), NULLABLE_ANNOTATIONS);
        return isNullable ? FlowValue.maybeNull("параметр помечен @Nullable", parameter) : FlowValue.parameter(index);
    }

    public static String declaredType(Type type) {
        return type.isClassOrInterfaceType() ? type.asClassOrInterfaceType().getNameAsString() : type.asString();
    }

    public static FlowValue typedUnknown(Type type) {
        String name = type.asString();
        if (INTEGRAL_TYPES.contains(name)) {
            return FlowValue.number(IntegralRange.type(name));
        }
        if (FloatingValue.supports(name)) {
            return FlowValue.floating(FloatingValue.unknown(name));
        }
        return BOOLEAN_TYPE.equals(name) ? FlowValue.bool() : FlowValue.unknown();
    }
    public static FlowValue literalValue(LiteralExpr literal) {
        try {
            if (literal instanceof DoubleLiteralExpr decimal) {
                String text = decimal.getValue().replace("_", "");
                boolean single = text.endsWith("f") || text.endsWith("F");
                return FlowValue.floating(
                        FloatingValue.of(single ? Float.parseFloat(text) : Double.parseDouble(text), single));
            }
            if (literal instanceof IntegerLiteralExpr integer) {
                long value = integer.asNumber().longValue();
                return FlowValue.number(IntegralRange.constant(value, false));
            }
            if (literal instanceof LongLiteralExpr longLiteral) {
                long value = longLiteral.asNumber().longValue();
                return FlowValue.number(IntegralRange.constant(value, true));
            }
            if (literal instanceof CharLiteralExpr character) {
                return FlowValue.number(character.asChar(), character.asChar());
            }
        } catch (RuntimeException exception) {
            // Запись числа, которую JavaParser не разобрал: значение неизвестно
            if (literal instanceof DoubleLiteralExpr) {
                return FlowValue.unknown();
            }
            return FlowValue.number(IntegralRange.full(literal instanceof LongLiteralExpr));
        }
        if (literal instanceof BooleanLiteralExpr bool) {
            return bool.getValue() ? FlowValue.number(1, 1) : FlowValue.number(0, 0);
        }
        return FlowValue.notNull("литерал", literal);
    }

    public static Sequence literalCollection(Expression expression) {
        if (!(expression instanceof MethodCallExpr call)
                || call.getScope().isEmpty()
                || !"of".equals(call.getNameAsString())
                || call.getArguments().size() > Sequence.LIMIT
                || !call.getArguments().stream().allMatch(Expression::isStringLiteralExpr)) {
            return null;
        }
        SequenceOps.Result result = SequenceOps.factory(
                call.getScope().get().toString(),
                "of",
                call.getArguments().stream()
                        .map(arg -> literalValue(arg.asStringLiteralExpr()))
                        .toList());
        return result != null && result.sequence().collection() ? result.sequence() : null;
    }

    /**
     * @return новая карта значений параметров: параметр с этим номером равен null
     */
    public static Map<Integer, FlowValue> nullParameter(int index, Parameter parameter) {
        Map<Integer, FlowValue> overrides = new HashMap<>();
        overrides.put(index, FlowValue.nullValue("параметр равен null", parameter));
        return overrides;
    }

    public static Map<Integer, FlowValue> nonNullParameter(int index, Parameter parameter) {
        Map<Integer, FlowValue> overrides = new HashMap<>();
        overrides.put(
                index,
                FlowValue.parameter(index).withNullness(FlowValue.Nullness.NOT_NULL, "параметр не null", parameter));
        return overrides;
    }
}
