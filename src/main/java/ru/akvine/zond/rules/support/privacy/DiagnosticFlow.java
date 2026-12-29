package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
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
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ArraySources;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.CallGraph.Call;
import ru.akvine.zond.rules.support.FactoryInputs;
import ru.akvine.zond.rules.support.FallbackSelection;
import ru.akvine.zond.rules.support.FormattedValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MessageArguments;
import ru.akvine.zond.rules.support.LogBindings.Field;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalPresence;
import ru.akvine.zond.rules.support.ProtectedProperties;
import ru.akvine.zond.rules.support.ReachingDefinitions;
import ru.akvine.zond.rules.support.SecretExposure;
import ru.akvine.zond.rules.support.StringLiterals;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Origin;
import ru.akvine.zond.enums.Confidence;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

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

        public default Optional<PrivateValue> current(Expression receiver, ObjectCreationExpr object, String property,
                                                       RenderFormat format, LocalMutations mutations,
                                                       Function<Expression, PrivateValue> evaluator) {
            return Optional.empty();
        }
    }

    public enum RenderFormat {
        TEXT, JACKSON, GSON
    }

    public record Member(TypeDeclaration<?> owner, Node declaration, String name) {
        public boolean matches(MethodCallExpr method) {
            return method.getArguments().isEmpty() && method.getScope().filter(scope -> !scope.isThisExpr()).isEmpty()
                    && DiagnosticLabels.name(method).equals(name)
                    && DiagnosticMethods.enclosing(method).orElse(null) == owner;
        }
    }

    public boolean projects(MethodDeclaration method, Member member) {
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
    public Assessment replay(Node site, List<Field> fields, List<Call> chain) {
        Evaluation evaluation = new Evaluation();
        Frame frame = new Frame(0);
        for (int i = chain.size() - 1; i >= 0; i--) {
            Call edge = chain.get(i);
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
            inner.parameters.put(declaration.getParameter(index), evaluation.evaluate(args.get(index), outer, 0));
        }
        return evaluation.evaluate(message, inner, 0).indirect(false);
    }

    public static final class Frame {
        public final ArgumentFacts facts = new ArgumentFacts();
        public final Map<Expression, PrivateValue> values = new IdentityHashMap<>();
        public final Map<Parameter, PrivateValue> parameters = new IdentityHashMap<>();
        public final MessageArguments messages;
        public final int calls;

        public Frame(int calls) {
            this.calls = calls;
            this.messages = calls == 0 ? MessageArguments.LOCAL
                    : new MessageArguments(new IdentityHashMap<>(), facts::constant);
        }
    }

    public final class Evaluation {
        private final Member probe;
        private boolean dependsOnArguments;
        private int remaining = MAX_NODES;

        public Evaluation() {
            this(null);
        }

        public Evaluation(Member probe) {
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
            if (depth > MAX_DEPTH || remaining-- <= 0) {
                return UNKNOWN;
            }
            Expression value = Nodes.unwrap(input);
            PrivateValue known = frame.values.get(value);
            if (known != null) {
                return known;
            }
            // Самоссылки и циклические определения локальных переменных.
            frame.values.put(value, UNKNOWN);
            PrivateValue result = expression(value, frame, depth + 1);
            frame.values.put(value, result);
            return result;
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
                String label = frame.messages.template(binary.getLeft()).orElse("");
                return evaluate(binary.getLeft(), frame, depth)
                        .or(fields(List.of(new Field(label, binary.getRight())), frame, depth));
            }
            if (value instanceof ConditionalExpr conditional) {
                Optional<Boolean> condition = frame.facts.condition(conditional.getCondition());
                if (condition.isPresent()) {
                    return evaluate(condition.get() ? conditional.getThenExpr() : conditional.getElseExpr(), frame, depth);
                }
                return evaluate(conditional.getThenExpr(), frame, depth)
                        .or(evaluate(conditional.getElseExpr(), frame, depth)).indirect(true);
            }
            if (value instanceof LambdaExpr lambda) {
                if (lambda.getExpressionBody().isPresent()) {
                    return evaluate(lambda.getExpressionBody().get(), frame, depth);
                }
                return alternatives(DiagnosticMethods.returns(lambda), frame, depth);
            }
            if (value instanceof ObjectCreationExpr object
                    && DiagnosticMethods.constructor(object.getType().getNameAsString())) {
                return aggregate(object.getArguments(), frame, depth);
            }
            if (value instanceof ObjectCreationExpr && probe == null) {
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

        public PrivateValue aggregate(List<? extends Expression> elements, Frame frame, int depth) {
            PrivateValue combined = SAFE;
            for (Expression element : elements) {
                if (remaining <= 0) {
                    break;
                }
                combined = combined.or(evaluate(element, frame, depth));
            }
            return combined;
        }

        public PrivateValue alternatives(List<Expression> options, Frame frame, int depth) {
            if (options.isEmpty()) {
                return UNKNOWN;
            }
            return aggregate(options, frame, depth).indirect(options.size() > 1);
        }

        public PrivateValue reference(Expression value, Frame frame, int depth) {
            Node declaration = LocalTypes.findDeclaration(value).orElse(null);
            if (value.isFieldAccessExpr()) {
                Expression scope = value.asFieldAccessExpr().getScope();
                Optional<PrivateValue> property = current(scope, DiagnosticLabels.name(value), RenderFormat.TEXT,
                        frame, depth);
                if (property.isPresent()) {
                    return property.get();
                }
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
            if (reference.isFieldAccessExpr() && properties.isProtectedValue(reference)) {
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
            return model.disclosed() || model.safe() ? model
                    : paths.through(DiagnosticLabels.byName(reference), write, "Объявлено чувствительное значение");
        }

        public Optional<PrivateValue> container(Expression receiver, Expression site, Frame frame, int depth) {
            return containers.evaluate(receiver, site, frame.facts, input -> evaluate(input, frame, depth));
        }

        public Optional<PrivateValue> current(Expression source, String property, RenderFormat format, Frame frame,
                                               int depth) {
            if (probe != null || remaining <= 0 || depth > MAX_DEPTH) {
                return Optional.empty();
            }
            Expression receiver = Nodes.unwrap(source);
            if (!(LocalTypes.initialExpression(receiver) instanceof ObjectCreationExpr object)) {
                return Optional.empty();
            }
            return rendering.current(receiver, object, property, format, mutations,
                    input -> evaluate(input, frame, depth));
        }

        public PrivateValue render(Expression source, RenderFormat format, Frame frame, int depth) {
            return current(source, null, format, frame, depth).orElseGet(() -> rendering.describe(source, format));
        }

        public PrivateValue invocation(MethodCallExpr method, Frame frame, int depth) {
            String name = method.getNameAsString();
            if (DiagnosticMethods.metric(name)) {
                return SAFE;
            }
            Expression copied = ArraySources.copiedFrom(method);
            if (copied != null) {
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
                Optional<MethodDeclaration> target = DiagnosticMethods.target(method);
                if (target.isPresent()) {
                    PrivateValue result = returned(method, target.get(), frame, depth);
                    if (probe != null || result.safe() || result.disclosed()) {
                        return result;
                    }
                }
            }
            if (probe != null && probe.matches(method)) {
                return PrivateValue.credential(Origin.MODEL, Confidence.PROBABLE);
            }
            if (SecretExposure.isProtectingCall(method)) {
                return SAFE;
            }
            Optional<FallbackSelection> fallback = FallbackSelection.of(method, presence);
            if (fallback.isPresent()) {
                return alternatives(fallback.get().choices(), frame, depth);
            }
            Optional<PrivateValue> replacement = TextReplacement.result(method, value -> evaluate(value, frame, depth));
            if (replacement.isPresent()) {
                return replacement.get();
            }
            if (probe == null && !method.getArguments().isEmpty()) {
                Optional<RenderFormat> formatOf = DiagnosticMethods.serializer(method);
                if (formatOf.isPresent()) {
                    PrivateValue model = render(method.getArgument(0), formatOf.get(), frame, depth);
                    if (model.safe() || model.disclosed()) {
                        return model;
                    }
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
            PrivateValue transferred = transferred(method, frame, depth);
            if (probe == null && !transferred.safe() && !transferred.disclosed()) {
                return rendering.describe(method, RenderFormat.TEXT);
            }
            return transferred;
        }

        public PrivateValue returned(MethodCallExpr method, MethodDeclaration target, Frame frame, int depth) {
            List<Expression> options = returns.computeIfAbsent(target, DiagnosticMethods::returns);
            if (options.isEmpty()) {
                return UNKNOWN;
            }
            Frame nested = bind(method, target, frame, depth);
            List<Expression> reachable = options.stream().filter(value -> nested.facts.reachable(value, target)).toList();
            return paths.through(alternatives(reachable, nested, depth), method,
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
                PrivateValue input = parameter.isVarArgs()
                        ? aggregate(method.getArguments().subList(i, method.getArguments().size()), frame, depth)
                        : evaluate(method.getArgument(i), frame, depth);
                nested.parameters.put(parameter, input);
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
                    value = value.or(aggregate(method.getArguments(), frame, depth));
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
