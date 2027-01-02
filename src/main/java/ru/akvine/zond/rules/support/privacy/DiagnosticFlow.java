package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ArraySources;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.CallGraph.Invocation;
import ru.akvine.zond.rules.support.FactoryInputs;
import ru.akvine.zond.rules.support.FallbackSelection;
import ru.akvine.zond.rules.support.FormattedValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MessageArguments;
import ru.akvine.zond.rules.support.LogBindings.Field;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalPresence;
import ru.akvine.zond.rules.support.PropertyAccess;
import ru.akvine.zond.rules.support.EncodingTransfers;
import ru.akvine.zond.rules.support.ProtectedProperties;
import ru.akvine.zond.rules.support.ReachingDefinitions;
import ru.akvine.zond.rules.support.SecretExposure;
import ru.akvine.zond.rules.support.StringLiterals;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Origin;
import ru.akvine.zond.rules.support.text.TextSnapshot;
import ru.akvine.zond.enums.Confidence;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.SAFE;
import static ru.akvine.zond.rules.support.privacy.PrivateValue.UNKNOWN;

/**
 * Обратный обход от конкретного места вывода. Привязка параметров принадлежит одному вызову.
 * Достигающие определения можно разделять между вызовами, результаты с разными аргументами нельзя.
 */
public final class DiagnosticFlow {
    private static final int MAX_DEPTH = 32;
    private static final int MAX_METHODS = 5;
    private static final int MAX_NODES = 320;

    private final ProtectedProperties properties;
    private final ObjectRendering rendering;
    private final DiagnosticPaths paths;
    private final LocalMutations mutations = new LocalMutations();
    private final BufferWrites buffers = new BufferWrites();
    private final ContainerValues containers;
    private final DiagnosticBindings bindings;
    private final OptionalPresence presence = new OptionalPresence();
    private final Map<Node, ReachingDefinitions> definitions = new IdentityHashMap<>();
    private final Map<MethodDeclaration, List<Expression>> returns = new IdentityHashMap<>();

    public DiagnosticFlow(ProtectedProperties properties) {
        this(properties, (value, format) -> UNKNOWN, new DiagnosticPaths(List.of()));
    }

    public DiagnosticFlow(ProtectedProperties properties, ObjectRendering rendering, DiagnosticPaths paths) {
        this(properties, rendering, paths, new DiagnosticBindings(List.of()));
    }

    public DiagnosticFlow(ProtectedProperties properties, ObjectRendering rendering, DiagnosticPaths paths,
                          DiagnosticBindings bindings) {
        this.properties = properties;
        this.bindings = bindings;
        this.rendering = rendering;
        this.paths = paths;
        this.containers = new ContainerValues(mutations, paths);
    }

    @FunctionalInterface
    public interface ObjectRendering {
        public PrivateValue describe(Expression expression, RenderFormat format);

        public default Optional<PrivateValue> current(Expression receiver, Construction construction, String property,
                                                       RenderObservation observation, LocalMutations mutations) {
            return Optional.empty();
        }
    }

    public enum Codec {
        TEXT, JACKSON, GSON
    }

    /** Для двух одноимённых классов разных модулей результат сериализации может различаться. */
    public record RenderFormat(Codec codec, TypeDeclaration<?> view) {
        public static final RenderFormat TEXT = new RenderFormat(Codec.TEXT, null);
        public static final RenderFormat JACKSON = new RenderFormat(Codec.JACKSON, null);
        public static final RenderFormat GSON = new RenderFormat(Codec.GSON, null);

        public boolean jackson() {
            return codec == Codec.JACKSON;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof RenderFormat format && codec == format.codec && view == format.view;
        }

        @Override
        public int hashCode() {
            return 31 * codec.hashCode() + System.identityHashCode(view);
        }
    }

    public boolean projects(MethodDeclaration method, RenderMember member) {
        List<Expression> options = returns.computeIfAbsent(method, DiagnosticMethods::returns);
        return new Evaluation(member).alternatives(options, new Frame(0), 0).disclosed();
    }

    public PrivateValue analyze(List<Field> fields) {
        return new Evaluation().fields(fields, new Frame(0), 0);
    }

    public record Assessment(PrivateValue value, boolean dependsOnArguments) {
    }

    public Assessment assess(List<Field> fields) {
        Evaluation evaluation = new Evaluation();
        PrivateValue value = evaluation.fields(fields, new Frame(0), 0);
        return new Assessment(value, evaluation.dependsOnArguments);
    }

    /** Цепочка собрана от места вывода к вызывающему коду, а аргументы вычисляются в прямом порядке. */
    public Assessment replay(Node site, List<Field> fields, List<Invocation> chain) {
        Evaluation evaluation = new Evaluation();
        Frame frame = new Frame(0);
        for (int i = chain.size() - 1; i >= 0; i--) {
            Invocation edge = chain.get(i);
            if (!frame.facts.reachable(edge.site(), edge.caller())) {
                return new Assessment(SAFE, false);
            }
            frame = evaluation.bind(edge.site(), edge.target(), frame, 0);
        }
        MethodDeclaration owner = chain.getFirst().target();
        if (!frame.facts.reachable(site, owner)) {
            return new Assessment(SAFE, false);
        }
        List<Field> displayed = fields;
        if (site instanceof MethodCallExpr call) {
            displayed = DiagnosticSinks.of(call, frame.messages).map(DiagnosticSinks.Output::fields).orElse(fields);
        }
        PrivateValue result = evaluation.fields(displayed, frame, 0).indirect(false);
        return new Assessment(paths.through(result, site, "Значение используется для диагностики"),
                evaluation.dependsOnArguments);
    }

    public PrivateValue constructed(ConstructorDeclaration declaration, List<Expression> args, Expression message) {
        Evaluation evaluation = new Evaluation();
        Frame outer = new Frame(0);
        Frame inner = new Frame(1);
        for (int index = 0; index < args.size(); index++) {
            Parameter parameter = declaration.getParameter(index);
            inner.parameters.put(parameter, evaluation.evaluate(args.get(index), outer, 0));
            inner.sources.put(parameter, new Argument(outer, List.of(args.get(index))));
        }
        return evaluation.evaluate(message, inner, 0).indirect(false);
    }

    /** Выражения относятся к кадру вызывающего метода, даже когда имя параметра совпадает с исходным. */
    public record Argument(Frame caller, List<Expression> values) {
    }

    public static final class Frame {
        public final Map<Parameter, PrivateValue> parameters = new IdentityHashMap<>();
        public final Map<Parameter, Argument> sources = new IdentityHashMap<>();
        public final MessageArguments messages;
        public final int calls;
        public final ArgumentFacts facts = new ArgumentFacts();
        public final Map<Expression, PrivateValue> values = new IdentityHashMap<>();
        private Map<RenderFormat, Map<Expression, PrivateValue>> renderings;

        /** Одно выражение может быть выведено и как текст, и через разные сериализаторы. */
        public Map<Expression, PrivateValue> values(RenderFormat format) {
            if (format == RenderFormat.TEXT) {
                return values;
            }
            if (renderings == null) {
                renderings = new HashMap<>();
            }
            return renderings.computeIfAbsent(format, ignored -> new IdentityHashMap<>());
        }

        public Frame(int calls) {
            this.calls = calls;
            this.messages = calls == 0 ? MessageArguments.LOCAL
                    : new MessageArguments(new IdentityHashMap<>(), facts::constant);
        }
    }

    public final class Evaluation {
        private final RenderMember probe;
        private boolean dependsOnArguments;
        private int remaining = MAX_NODES;

        public Evaluation() {
            this(null);
        }

        public Evaluation(RenderMember probe) {
            this.probe = probe;
        }

        public PrivateValue fields(List<Field> fields, Frame frame, int depth) {
            PrivateValue result = SAFE;
            for (Field field : fields) {
                if (remaining <= 0) {
                    break;
                }
                Expression expression = Nodes.unwrap(field.value());
                PrivateValue value = evaluate(expression, frame, depth);
                if (probe == null && !value.disclosed() && !value.safe()) {
                    value = DiagnosticLabels.label(field.label(), expression);
                }
                result = result.or(value);
            }
            return result;
        }

        public PrivateValue evaluate(Expression input, Frame frame, int depth) {
            return evaluate(input, frame, depth, RenderFormat.TEXT);
        }

        public PrivateValue evaluate(Expression input, Frame frame, int depth, RenderFormat format) {
            if (depth > MAX_DEPTH || remaining-- <= 0) {
                return UNKNOWN;
            }
            Expression value = Nodes.unwrap(input);
            Map<Expression, PrivateValue> values = frame.values(format);
            PrivateValue known = values.get(value);
            if (known != null) {
                return known;
            }
            // Самоссылки и циклические определения локальных переменных.
            values.put(value, UNKNOWN);
            PrivateValue result = format == RenderFormat.TEXT ? expression(value, frame, depth + 1)
                    : serialized(value, frame, depth + 1, format);
            values.put(value, result);
            return result;
        }

        /** Выбор полей вложенных объектов определяется форматом всего документа. */
        public PrivateValue serialized(Expression value, Frame frame, int depth, RenderFormat format) {
            if (value.isCastExpr()) {
                return evaluate(value.asCastExpr().getExpression(), frame, depth, format);
            }
            if (value instanceof ConditionalExpr choice) {
                return conditional(choice, frame, depth, format);
            }
            Optional<PrivateValue> contents = containers.evaluate(value, value,
                    observation(value, format, frame, depth));
            if (contents.isPresent()) {
                return contents.get();
            }
            Optional<PrivateValue> instance = current(value, null, format, frame, depth);
            if (instance.isPresent()) {
                return instance.get();
            }
            if (value.isNameExpr()) {
                Node declaration = LocalTypes.findDeclaration(value).orElse(null);
                if (declaration instanceof Parameter parameter && frame.sources.containsKey(parameter)) {
                    Argument argument = frame.sources.get(parameter);
                    return aggregate(argument.values(), argument.caller(), depth, format);
                }
                Expression origin = LocalTypes.initialExpression(value);
                if (origin != value) {
                    PrivateValue initial = evaluate(origin, frame, depth, format);
                    if (initial.safe() || initial.disclosed()) {
                        return paths.through(initial, declaration, "Значение присвоено переменной");
                    }
                }
            }
            if (value instanceof MethodCallExpr call) {
                Optional<PrivateValue> result = serializedCall(call, frame, depth, format);
                if (result.isPresent()) {
                    return result.get();
                }
            }
            PrivateValue model = rendering.describe(value, format);
            if (model.safe() || model.disclosed()) {
                return model;
            }
            return evaluate(value, frame, depth);
        }

        public Optional<PrivateValue> serializedCall(MethodCallExpr method, Frame frame, int depth, RenderFormat format) {
            if (frame.calls < MAX_METHODS) {
                Optional<MethodDeclaration> target = DiagnosticMethods.target(method);
                if (target.isPresent()) {
                    PrivateValue result = returned(method, target.get(), frame, depth, format);
                    if (result.safe() || result.disclosed()) {
                        return Optional.of(result);
                    }
                }
            }
            Optional<FallbackSelection> fallback = FallbackSelection.of(method, presence);
            if (fallback.isPresent()) {
                return Optional.of(alternatives(fallback.get().choices(), frame, depth, format));
            }
            Optional<PrivateValue> sequence = projected(method, frame, depth, format);
            if (sequence.isPresent()) {
                return sequence;
            }
            Expression splitInput = LexicalParts.input(method);
            if (splitInput != null) {
                return Optional.of(evaluate(splitInput, frame, depth, format).indirect(false));
            }
            if (format.jackson()) {
                EncodingTransfers encoded = EncodingTransfers.of(method);
                if (encoded.kind() == EncodingTransfers.Kind.BYTE_BUFFER) {
                    return Optional.of(evaluate(encoded.input(), frame, depth).indirect(false));
                }
            }
            if (DiagnosticMethods.wrapsValue(method, format)) {
                return Optional.of(evaluate(method.getArgument(0), frame, depth, format));
            }
            if (ContainerValues.reads(method)) {
                return containers.evaluate(method.getScope().orElseThrow(), method,
                        observation(method, format, frame, depth));
            }
            return Optional.empty();
        }

        public Optional<PrivateValue> projected(MethodCallExpr method, Frame frame, int depth, RenderFormat format) {
            if (probe != null || frame.calls >= MAX_METHODS) {
                return Optional.empty();
            }
            return StreamProjection.of(method)
                    .map(stream -> stream.evaluate(this, frame, depth, format))
                    .filter(value -> value.safe() || value.disclosed())
                    .map(value -> paths.through(value.indirect(true), method, "Результат преобразования элементов"));
        }

        public PrivateValue conditional(ConditionalExpr choice, Frame frame, int depth, RenderFormat format) {
            Optional<Boolean> condition = frame.facts.condition(choice.getCondition());
            if (condition.isPresent()) {
                Expression branch = condition.get() ? choice.getThenExpr() : choice.getElseExpr();
                return evaluate(branch, frame, depth, format);
            }
            return evaluate(choice.getThenExpr(), frame, depth, format)
                    .or(evaluate(choice.getElseExpr(), frame, depth, format)).indirect(true);
        }

        public PrivateValue expression(Expression value, Frame frame, int depth) {
            if (value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()) {
                return probe == null ? DiagnosticSources.literal(StringLiterals.textOf(value).orElse("")) : SAFE;
            }
            if (value.isNameExpr() || value.isFieldAccessExpr()) {
                return reference(value, frame, depth);
            }
            if (value.isArrayAccessExpr()) {
                Expression array = value.asArrayAccessExpr().getName();
                Expression element = frame.messages.element(array, value.asArrayAccessExpr().getIndex());
                if (element != null) {
                    return evaluate(element, frame, depth);
                }
                return container(array, value, frame, depth).orElseGet(() -> evaluate(array, frame, depth));
            }
            if (value instanceof MethodCallExpr call) {
                return invocation(call, frame, depth);
            }
            if (value instanceof BinaryExpr binary) {
                if (binary.getOperator() != BinaryExpr.Operator.PLUS) {
                    return SAFE;
                }
                Optional<PrivateValue> masked = EmailRedaction.result(binary, part -> evaluate(part, frame, depth));
                if (masked.isPresent()) {
                    return masked.get();
                }
                String label = frame.messages.template(binary.getLeft()).orElse("");
                return evaluate(binary.getLeft(), frame, depth)
                        .or(fields(List.of(new Field(label, binary.getRight())), frame, depth));
            }
            if (value instanceof ConditionalExpr conditional) {
                return conditional(conditional, frame, depth, RenderFormat.TEXT);
            }
            if (value instanceof MethodReferenceExpr reference) {
                return supplied(reference, frame, depth);
            }
            if (value instanceof LambdaExpr lambda) {
                if (lambda.getExpressionBody().isPresent()) {
                    return evaluate(lambda.getExpressionBody().get(), frame, depth);
                }
                return alternatives(DiagnosticMethods.returns(lambda), frame, depth);
            }
            if (value instanceof ObjectCreationExpr object
                    && DiagnosticMethods.constructor(object.getType().getNameAsString())) {
                return TextDisclosure.emptyString(object) ? SAFE : aggregate(object.getArguments(), frame, depth);
            }
            if (value instanceof ObjectCreationExpr && probe == null) {
                if (ContainerValues.kind(value) != null) {
                    return container(value, value, frame, depth).orElse(UNKNOWN);
                }
                return render(value, RenderFormat.TEXT, frame, depth);
            }
            if (value.isCastExpr()) {
                return evaluate(value.asCastExpr().getExpression(), frame, depth);
            }
            if (value.isAssignExpr()) {
                return evaluate(value.asAssignExpr().getValue(), frame, depth);
            }
            if (value.isArrayCreationExpr() && value.asArrayCreationExpr().getInitializer().isPresent()) {
                return evaluate(value.asArrayCreationExpr().getInitializer().get(), frame, depth);
            }
            if (value instanceof ArrayInitializerExpr array) {
                return aggregate(array.getValues(), frame, depth);
            }
            return value.isNullLiteralExpr() || value.isBooleanLiteralExpr() || value.isInstanceOfExpr() ? SAFE : UNKNOWN;
        }

        public PrivateValue supplied(MethodReferenceExpr reference, Frame frame, int depth) {
            String name = reference.getIdentifier();
            if (DiagnosticMethods.metric(name)) {
                return SAFE;
            }
            Expression scope = Nodes.unwrap(reference.getScope());
            String property = PropertyAccess.readProperty(name).orElse(name);
            if (!name.equals("toString")) {
                Optional<PrivateValue> member = current(scope, property, RenderFormat.TEXT, frame, depth);
                if (member.isPresent()) {
                    return member.get();
                }
            }
            if (probe == null && !name.equals("new")) {
                PrivateValue named = DiagnosticLabels.key(property, Origin.NAME);
                if (named.disclosed()) {
                    return paths.through(named, reference, "Свойство прочитано при формировании записи");
                }
            }
            if (!DiagnosticMethods.passesReceiver(name)) {
                return UNKNOWN;
            }
            if (scope.isTypeExpr()) {
                String receiver = DiagnosticLabels.name(scope);
                Node declaration = receiver.isBlank() ? null : LocalTypes.findDeclaration(scope, receiver).orElse(null);
                return declaration == null ? UNKNOWN : definition(scope, declaration, frame, depth);
            }
            return evaluate(scope, frame, depth);
        }

        public PrivateValue aggregate(List<? extends Expression> elements, Frame frame, int depth) {
            return aggregate(elements, frame, depth, RenderFormat.TEXT);
        }

        public PrivateValue aggregate(List<? extends Expression> elements, Frame frame, int depth, RenderFormat format) {
            PrivateValue combined = SAFE;
            for (Expression element : elements) {
                if (remaining <= 0) {
                    break;
                }
                combined = combined.or(evaluate(element, frame, depth, format));
            }
            return combined;
        }

        public PrivateValue alternatives(List<Expression> options, Frame frame, int depth) {
            return alternatives(options, frame, depth, RenderFormat.TEXT);
        }

        public PrivateValue alternatives(List<Expression> options, Frame frame, int depth, RenderFormat format) {
            if (options.isEmpty()) {
                return UNKNOWN;
            }
            return aggregate(options, frame, depth, format).indirect(options.size() > 1);
        }

        public PrivateValue reference(Expression value, Frame frame, int depth) {
            if (probe != null && probe.readsParentField(value)) {
                return PrivateValue.credential(Origin.MODEL, Confidence.PROBABLE);
            }
            Node declaration = LocalTypes.findDeclaration(value).orElse(null);
            if (declaration == null) {
                declaration = ConstantDeclarations.externalField(value)
                        .filter(ConstantDeclarations::stable).orElse(null);
            }
            if (value.isFieldAccessExpr()) {
                Expression scope = value.asFieldAccessExpr().getScope();
                Optional<PrivateValue> property = current(scope, DiagnosticLabels.name(value), RenderFormat.TEXT,
                        frame, depth);
                if (property.isPresent()) {
                    return property.get();
                }
            }
            Node binding = declaration;
            Optional<PrivateValue> written = buffers.current(value, binding, frame.facts,
                    () -> definition(value, binding, frame, depth), input -> evaluate(input, frame, depth));
            if (written.isPresent()) {
                return written.get();
            }
            if (declaration instanceof VariableDeclarator && value.isNameExpr()) {
                Optional<PrivateValue> contents = container(value, value, frame, depth);
                if (contents.isPresent()) {
                    return contents.get();
                }
                Optional<PrivateValue> instance = current(value, null, RenderFormat.TEXT, frame, depth);
                if (instance.isPresent()) {
                    return instance.get();
                }
            }
            if (value instanceof NameExpr name && declaration != null && ConstantValues.isReassigned(declaration)) {
                Set<Node> writes = Nodes.enclosingCallable(name)
                        .map(owner -> definitions.computeIfAbsent(owner, ReachingDefinitions::of))
                        .flatMap(flow -> flow.definitionsOf(name)).orElse(Set.of());
                if (!writes.isEmpty()) {
                    PrivateValue result = SAFE;
                    for (Node write : writes) {
                        if (remaining <= 0) {
                            break;
                        }
                        result = result.or(definition(value, write, frame, depth));
                    }
                    return result.indirect(writes.size() > 1);
                }
            }
            return definition(value, declaration, frame, depth);
        }

        public PrivateValue definition(Expression reference, Node write, Frame frame, int depth) {
            if (probe != null && write == probe.declaration()) {
                return PrivateValue.credential(Origin.MODEL, Confidence.PROBABLE);
            }
            PrivateValue rhs = UNKNOWN;
            if (write instanceof Parameter parameter && frame.parameters.containsKey(parameter)) {
                return frame.parameters.get(parameter);
            }
            if (write instanceof Parameter && frame.calls == 0) {
                dependsOnArguments = true;
            }
            if (write instanceof VariableDeclarator variable && variable.getInitializer().isPresent()) {
                rhs = evaluate(variable.getInitializer().get(), frame, depth);
            } else if (write instanceof AssignExpr assignment) {
                rhs = evaluate(assignment.getValue(), frame, depth);
            }
            if (rhs.safe() || rhs.disclosed()) {
                return paths.through(rhs.indirect(false), write, "Значение присвоено переменной");
            }
            if (probe != null) {
                return UNKNOWN;
            }
            boolean member = reference.isFieldAccessExpr() || write instanceof VariableDeclarator variable
                    && variable.getParentNode().orElse(null) instanceof FieldDeclaration;
            if (member && properties.isProtectedValue(reference)) {
                return SAFE;
            }
            PrivateValue binding = bindings.annotation(write);
            if (!binding.disclosed() && reference.isFieldAccessExpr()) {
                binding = bindings.property(reference);
            }
            if (binding.disclosed()) {
                return paths.through(binding, write, "Источник указан аннотацией");
            }
            PrivateValue model = rendering.describe(reference, RenderFormat.TEXT);
            return model.disclosed() || model.safe() || LexicalParts.lexicalName(write) ? model
                    : paths.through(DiagnosticLabels.byName(reference), write, "Объявлено чувствительное значение");
        }

        public Optional<PrivateValue> container(Expression receiver, Expression site, Frame frame, int depth) {
            return containers.evaluate(receiver, site, observation(site, RenderFormat.TEXT, frame, depth));
        }

        public Optional<PrivateValue> current(Expression source, String property, RenderFormat format, Frame frame,
                                               int depth) {
            if (probe != null || remaining <= 0 || depth > MAX_DEPTH) {
                return Optional.empty();
            }
            Expression receiver = Nodes.unwrap(source);
            return instance(receiver, property, observation(receiver, format, frame, depth));
        }

        public Optional<PrivateValue> instance(Expression receiver, String property, RenderObservation observation) {
            Expression initial = LocalTypes.initialExpression(receiver);
            return Construction.of(initial, mutations)
                    .flatMap(creation -> rendering.current(receiver, creation, property, observation, mutations));
        }

        public RenderObservation observation(Expression site, RenderFormat format, Frame frame, int depth) {
            return new RenderObservation(site, format, frame.facts,
                    (value, mode) -> retained(value, site, mode, frame, depth),
                    value -> evaluate(value, frame, depth));
        }

        public PrivateValue retained(Expression input, Expression site, RenderFormat format, Frame frame, int depth) {
            if (depth > MAX_DEPTH || remaining <= 0) {
                return UNKNOWN;
            }
            Expression value = Nodes.unwrap(input);
            if (probe == null && site != value && site.getBegin().isPresent() && value.getEnd().isPresent()
                    && value.getEnd().get().isBefore(site.getBegin().get())) {
                Expression initial = LocalTypes.initialExpression(value);
                if (initial.isObjectCreationExpr() || initial.isMethodCallExpr()
                        || initial.isArrayCreationExpr() || initial.isArrayInitializerExpr()) {
                    remaining--;
                    RenderObservation observation = observation(site, format, frame, depth + 1);
                    Optional<PrivateValue> contents = containers.evaluate(value, value, observation);
                    if (contents.isPresent()) {
                        return contents.get();
                    }
                    Optional<PrivateValue> instance = instance(value, null, observation);
                    if (instance.isPresent()) {
                        return instance.get();
                    }
                }
            }
            return evaluate(input, frame, depth, format);
        }

        public PrivateValue render(Expression source, RenderFormat format, Frame frame, int depth) {
            return current(source, null, format, frame, depth).orElseGet(() -> rendering.describe(source, format));
        }

        public PrivateValue invocation(MethodCallExpr method, Frame frame, int depth) {
            String name = method.getNameAsString();
            if (DiagnosticMethods.metric(name)) {
                return SAFE;
            }
            Optional<TextSnapshot> text = TextSnapshot.method(method);
            if (text.isPresent()) {
                return aggregate(text.get().inputs(), frame, depth).indirect(text.get().conditional());
            }
            Expression copied = ArraySources.copiedFrom(method);
            if (copied != null) {
                if (TextDisclosure.emptyCopy(method)) {
                    return SAFE;
                }
                FactoryInputs array = frame.messages.snapshot(method);
                return array == null ? evaluate(copied, frame, depth).indirect(true)
                        : aggregate(array.values(), frame, depth);
            }
            if (ContainerValues.reads(method)) {
                Optional<PrivateValue> contents = container(method.getScope().orElseThrow(), method, frame, depth);
                if (contents.isPresent()) {
                    return contents.get();
                }
            }
            if (ContainerValues.kind(method) != null) {
                return container(method, method, frame, depth).orElse(UNKNOWN);
            }
            if (probe == null && Construction.candidate(method)) {
                Optional<PrivateValue> constructed = current(method, null, RenderFormat.TEXT, frame, depth);
                if (constructed.isPresent()) {
                    return constructed.get();
                }
            }
            if (method.getArguments().isEmpty() && method.getScope().isPresent() && !name.equals("toString")) {
                Optional<PrivateValue> property = current(method.getScope().get(), DiagnosticLabels.name(method),
                        RenderFormat.TEXT, frame, depth);
                if (property.isPresent()) {
                    return property.get();
                }
            }
            Optional<List<Field>> format = FormattedValues.string(method, frame.messages);
            if (format.isPresent()) {
                return fields(format.get(), frame, depth);
            }
            PrivateValue read = probe == null ? bindings.setting(method) : UNKNOWN;
            if (probe == null && !read.disclosed()) {
                read = DiagnosticSources.read(method);
            }
            if (read.disclosed()) {
                return paths.through(read, method, "Чтение чувствительной настройки или параметра");
            }
            if (frame.calls < MAX_METHODS) {
                Optional<MethodDeclaration> target = probe == null ? DiagnosticMethods.target(method)
                        : probe.accessor(method).or(() -> DiagnosticMethods.target(method));
                if (target.isPresent()) {
                    PrivateValue result = returned(method, target.get(), frame, depth, RenderFormat.TEXT);
                    if (probe != null || result.safe() || result.disclosed()) {
                        return result;
                    }
                }
            }
            if (probe != null && probe.matches(method)) {
                return PrivateValue.credential(Origin.MODEL, Confidence.PROBABLE);
            }
            Expression splitInput = LexicalParts.input(method);
            if (splitInput != null) {
                return evaluate(splitInput, frame, depth).indirect(false);
            }
            EncodingTransfers encoded = EncodingTransfers.of(method);
            if (encoded.kind() == EncodingTransfers.Kind.VALUE) {
                return evaluate(encoded.input(), frame, depth).indirect(false);
            }
            if (encoded.kind() == EncodingTransfers.Kind.COUNT || encoded.kind() == EncodingTransfers.Kind.BYTE_BUFFER) {
                return SAFE;
            }
            if (SecretExposure.isProtectingCall(method)) {
                return SAFE;
            }
            Optional<FallbackSelection> fallback = FallbackSelection.of(method, presence);
            if (fallback.isPresent()) {
                return alternatives(fallback.get().choices(), frame, depth);
            }
            Optional<PrivateValue> part = TextDisclosure.result(method, value -> evaluate(value, frame, depth));
            if (part.isPresent()) {
                return part.get();
            }
            Optional<PrivateValue> replacement = TextReplacement.result(method, value -> evaluate(value, frame, depth));
            if (replacement.isPresent()) {
                return replacement.get();
            }
            if (probe == null && !method.getArguments().isEmpty()) {
                Optional<RenderFormat> formatOf = DiagnosticMethods.serializer(method);
                if (formatOf.isPresent()) {
                    return evaluate(method.getArgument(0), frame, depth, formatOf.get());
                }
            }
            if (probe == null && method.getArguments().isEmpty()) {
                PrivateValue named = bindings.property(method);
                if (!named.disclosed()) {
                    named = DiagnosticLabels.byName(method);
                }
                if (named.disclosed()) {
                    return properties.isProtectedValue(method) ? SAFE
                            : paths.through(named, method, "Получено чувствительное свойство");
                }
            }
            Optional<PrivateValue> sequence = projected(method, frame, depth, RenderFormat.TEXT);
            if (sequence.isPresent()) {
                return sequence.get();
            }
            PrivateValue transferred = transferred(method, frame, depth);
            if (probe == null && !transferred.safe() && !transferred.disclosed()) {
                return rendering.describe(method, RenderFormat.TEXT);
            }
            return transferred;
        }

        public PrivateValue returned(MethodCallExpr method, MethodDeclaration target, Frame frame, int depth,
                                     RenderFormat format) {
            List<Expression> options = returns.computeIfAbsent(target, DiagnosticMethods::returns);
            if (options.isEmpty()) {
                return UNKNOWN;
            }
            Frame nested = bind(method, target, frame, depth);
            List<Expression> reachable = options.stream().filter(value -> nested.facts.reachable(value, target)).toList();
            return paths.through(alternatives(reachable, nested, depth, format), method,
                    "Значение возвращает метод " + method.getNameAsString());
        }

        public Frame bind(MethodCallExpr method, MethodDeclaration target, Frame frame, int depth) {
            Frame nested = new Frame(frame.calls + 1);
            for (int i = 0; i < target.getParameters().size(); i++) {
                Parameter parameter = target.getParameter(i);
                if (i >= method.getArguments().size() && !parameter.isVarArgs()) {
                    break;
                }
                if (parameter.isVarArgs() || parameter.getType().isArrayType()) {
                    FactoryInputs array = frame.messages.parameter(method, parameter, i);
                    if (array != null) {
                        bindArray(parameter, array, frame, nested, depth);
                        continue;
                    }
                }
                List<Expression> args = parameter.isVarArgs()
                        ? method.getArguments().subList(i, method.getArguments().size())
                        : List.of(method.getArgument(i));
                nested.sources.put(parameter, new Argument(frame, args));
                nested.parameters.put(parameter, aggregate(args, frame, depth));
                if (!parameter.isVarArgs()) {
                    frame.facts.constant(method.getArgument(i)).ifPresent(value -> nested.facts.bind(parameter, value));
                }
            }
            return nested;
        }

        public void bindArray(Parameter parameter, FactoryInputs array, Frame caller, Frame callee, int depth) {
            PrivateValue combined = SAFE;
            for (Expression element : array.values()) {
                if (remaining <= 0) {
                    break;
                }
                // Выражение из вызывающего метода. В следующем методе его имена могут означать другое.
                PrivateValue value = evaluate(element, caller, depth);
                callee.values.put(Nodes.unwrap(element), value);
                combined = combined.or(value);
            }
            callee.messages.arrays().put(parameter, array);
            callee.parameters.put(parameter, combined);
            callee.sources.put(parameter, new Argument(caller, array.values()));
        }

        public PrivateValue transferred(MethodCallExpr method, Frame frame, int depth) {
            String name = method.getNameAsString();
            PrivateValue value = SAFE;
            boolean found = false;
            if (DiagnosticMethods.passesReceiver(name) && method.getScope().isPresent()) {
                value = evaluate(method.getScope().get(), frame, depth);
                found = true;
            }
            if (!method.getArguments().isEmpty()) {
                if (DiagnosticMethods.passesAll(name)) {
                    int start = DiagnosticMethods.omitsSeparator(method, frame.messages) ? 1 : 0;
                    List<Expression> args = method.getArguments();
                    value = value.or(aggregate(args.subList(start, args.size()), frame, depth));
                    found = true;
                } else if (DiagnosticMethods.passesFirst(name)) {
                    value = value.or(evaluate(method.getArgument(0), frame, depth));
                    found = true;
                }
            }
            return found ? value.indirect(false) : UNKNOWN;
        }
    }
}
