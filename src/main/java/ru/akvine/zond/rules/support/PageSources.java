package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.models.SourceFile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Обратный обход от размера страницы до конкретного значения HTTP-запроса. */
public final class PageSources {
    private static final int MAX_STEPS = 256;
    private static final int MAX_DEPTH = 26;
    private final Map<Node, LocalDefinitions> definitions = new IdentityHashMap<>();
    private final CallGraph graph;
    private final ProjectClasses classes;
    private final PropertyProjection projection;
    private final RequestBounds validation;

    public PageSources(List<SourceFile> sources) {
        this.graph = CallGraph.of(sources);
        this.classes = graph.classes();
        this.projection = new PropertyProjection(classes);
        this.validation = new RequestBounds(classes, RequestBounds.Quantity.NUMBER);
    }

    public record Input(Parameter parameter, List<String> properties, boolean inactive, List<MethodCallExpr> route) {
        public String label() {
            String name = parameter.getNameAsString();
            return properties.isEmpty() ? name : name + "." + String.join(".", properties);
        }
    }

    public record Binding(MethodDeclaration target, MethodCallExpr call, Binding parent) {
    }

    public List<Input> inputs(Expression size) {
        Search search = new Search();
        search.visit(size, List.of(), null, 0);
        return search.inputs;
    }

    public final class Search {
        private final List<Input> inputs = new ArrayList<>();
        private final List<MethodCallExpr> route = new ArrayList<>();
        private final Set<Node> visiting = Collections.newSetFromMap(new IdentityHashMap<>());
        private int remaining = MAX_STEPS;

        public void visit(Expression input, List<String> path, Binding binding, int depth) {
            Expression value = Nodes.unwrap(input);
            if (--remaining < 0 || depth >= MAX_DEPTH || path.size() > 8 || value.isLiteralExpr()
                    || ConstantValues.isUnreachable(value, null) || !visiting.add(value)) {
                return;
            }
            try {
                boolean limited = path.isEmpty() ? PageBounds.protectedAt(value, value, graph)
                        : value.isNameExpr() && new PropertyGuards(value, path, graph).guarded();
                if (!limited) {
                    follow(value, path, binding, depth + 1);
                }
            } finally {
                visiting.remove(value);
            }
        }

        public void follow(Expression value, List<String> path, Binding binding, int depth) {
            if (value.isCastExpr()) {
                visit(value.asCastExpr().getExpression(), path, binding, depth);
            } else if (value.isConditionalExpr()) {
                visit(value.asConditionalExpr().getThenExpr(), path, binding, depth);
                visit(value.asConditionalExpr().getElseExpr(), path, binding, depth);
            } else if (value instanceof BinaryExpr binary) {
                visit(binary.getLeft(), path, binding, depth);
                visit(binary.getRight(), path, binding, depth);
            } else if (value.isUnaryExpr()) {
                visit(value.asUnaryExpr().getExpression(), path, binding, depth);
            } else if (value instanceof FieldAccessExpr field) {
                visit(field.getScope(), PropertyProjection.prepend(field.getNameAsString(), path), binding, depth);
            } else if (value instanceof NameExpr name) {
                name(name, path, binding, depth);
            } else if (value instanceof MethodCallExpr call) {
                call(call, path, binding, depth);
            } else if (value instanceof ObjectCreationExpr creation && !path.isEmpty()) {
                PropertyProjection.Component component = projection.component(creation, path);
                if (component != null) {
                    visit(component.value(), path.subList(component.consumed(), path.size()), binding, depth);
                }
            }
        }

        public void name(NameExpr name, List<String> path, Binding binding, int depth) {
            Node declared = LocalTypes.findDeclaration(name).orElse(null);
            Node scope = Nodes.enclosingCallable(name).orElse(null);
            if (declared == null || scope == null) {
                return;
            }
            if (!path.isEmpty()) {
                for (Expression write : PropertyProjection.writes(name, path.getFirst())) {
                    visit(write, PropertyProjection.tail(path), binding, depth);
                    if (!Branches.isConditionalWithin(write, scope)) {
                        return;
                    }
                }
            }
            if (ConstantValues.isReassigned(declared)) {
                LocalDefinitions local = definitions.computeIfAbsent(scope, LocalDefinitions::new);
                Set<Node> reaching = local.reaching(name);
                for (Node definition : reaching) {
                    if (definition instanceof UnaryExpr update) {
                        visit(update.getExpression(), path, binding, depth);
                        continue;
                    }
                    if (definition instanceof AssignExpr assignment && assignment.getOperator() != AssignExpr.Operator.ASSIGN
                            && LocalDefinitions.sameTarget(assignment, declared)) {
                        if (assignment.getOperator() != AssignExpr.Operator.REMAINDER || !PageBounds.cap(assignment.getValue())) {
                            visit(assignment.getTarget(), path, binding, depth);
                            visit(assignment.getValue(), path, binding, depth);
                        }
                        continue;
                    }
                    Expression source = LocalDefinitions.writtenValue(definition);
                    if (source != null && (definition == declared || LocalDefinitions.sameTarget(definition, declared))) {
                        visit(source, path, binding, depth);
                    }
                }
                if (!reaching.isEmpty() && !reaching.contains(declared)) {
                    return;
                }
            } else {
                Expression initial = LocalTypes.initialExpression(name);
                if (initial != name) {
                    visit(initial, path, binding, depth);
                    return;
                }
            }
            if (declared instanceof Parameter parameter
                    && parameter.getParentNode().orElse(null) instanceof MethodDeclaration owner) {
                parameter(parameter, owner, path, binding, depth);
            }
        }

        public void parameter(Parameter parameter, MethodDeclaration method, List<String> path, Binding binding, int depth) {
            int index = method.getParameters().indexOf(parameter);
            if (index < 0) {
                return;
            }
            if (binding != null && binding.target() == method && binding.call().getArguments().size() > index) {
                visit(binding.call().getArgument(index), path, binding.parent(), depth);
                return;
            }
            Handlers.Handler handler = Handlers.of(method, classes).orElse(null);
            if (handler != null) {
                RequestBounds.Result result = validation.check(handler, parameter, path);
                if (result == RequestBounds.Result.OPEN || result == RequestBounds.Result.INACTIVE) {
                    inputs.add(new Input(parameter, List.copyOf(path), result == RequestBounds.Result.INACTIVE,
                            List.copyOf(route.reversed())));
                }
                return;
            }
            for (CallGraph.Call entry : graph.callsTo(method)) {
                if (remaining <= 0) {
                    return;
                }
                MethodCallExpr call = entry.site();
                if (call.getArguments().size() > index && entry.caller() != method && graph.targetsOf(call).size() == 1
                        && !ConstantValues.isUnreachable(call, null)) {
                    route.add(call);
                    visit(call.getArgument(index), path, binding, depth);
                    route.removeLast();
                }
            }
        }

        public void call(MethodCallExpr call, List<String> path, Binding binding, int depth) {
            if (path.isEmpty() && (JavaApiTypes.isMath(call)
                    || Evidence.named(call, "parseInt", "parseLong", "valueOf", "requireNonNull", "requireNonNullElse"))) {
                for (Expression argument : call.getArguments()) {
                    visit(argument, path, binding, depth);
                }
                return;
            }
            if (Evidence.named(call, "orElse", "orElseThrow", "get", "getAsInt")
                    && call.getScope().map(LocalTypes::initialExpression).orElse(null) instanceof MethodCallExpr factory
                    && Evidence.named(factory, "of", "ofNullable") && factory.getArguments().size() == 1
                    && (LibrarySymbols.on(factory, "java.util.Optional") || LibrarySymbols.on(factory, "java.util.OptionalInt"))) {
                visit(factory.getArgument(0), path, binding, depth);
                return;
            }
            if (!path.isEmpty() && PropertyProjection.chain(call)) {
                if (PropertyProjection.setter(call, path.getFirst())) {
                    visit(call.getArgument(0), PropertyProjection.tail(path), binding, depth);
                } else {
                    visit(call.getScope().orElseThrow(), path, binding, depth);
                }
                return;
            }
            List<MethodDeclaration> targets = graph.targetsOf(call);
            MethodDeclaration target = targets.size() == 1 ? targets.getFirst() : null;
            if (call.getArguments().isEmpty() && call.getScope().isPresent()) {
                if (Evidence.named(call, "intValue", "longValue")) {
                    visit(call.getScope().get(), path, binding, depth);
                    return;
                }
                String property = PropertyProjection.getter(call, target, graph, 0);
                if (property != null) {
                    visit(call.getScope().get(), PropertyProjection.prepend(property, path), binding, depth);
                    return;
                }
            }
            if (target == null || target.getBody().isEmpty()) {
                return;
            }
            Binding arguments = new Binding(target, call, binding);
            for (Expression returned : InvocationFrame.returns(target)) {
                visit(returned, path, arguments, depth);
            }
        }
    }
}
