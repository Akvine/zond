package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.StreamSources.Kind;
import ru.akvine.zond.rules.support.StreamSources.Origin;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Подстановки учитывают конкретный вызов. Буфер у одного клиента не относится к другому клиенту того же метода. */
public final class StreamBindings {
    private static final int MAX_STEPS = 64;
    private static final int MAX_DEPTH = 16;
    private final Map<Node, LocalDefinitions> definitions = new IdentityHashMap<>();
    private final ConstructorFields fields = new ConstructorFields(new PersistenceAccessors());
    private final CallGraph graph;

    public StreamBindings(CallGraph graph) {
        this.graph = graph;
    }

    /** На одном пути метод встречается один раз. Входы и возвраты обходятся в разных направлениях. */
    public record Path(MethodDeclaration method, MethodCallExpr call, Path previous) {
        public static MethodCallExpr invocation(Path path, Node target) {
            for (Path frame = path; frame != null; frame = frame.previous()) {
                if (frame.method() == target) {
                    return frame.call();
                }
            }
            return null;
        }

        /** Аргумент вычисляется в контексте вызывающего кода. Это важно и для pass(pass(stream)). */
        public Path leave(MethodDeclaration callee) {
            if (method == callee) {
                return previous;
            }
            return previous == null ? this : new Path(method, call, previous.leave(callee));
        }

        /** После подстановки внешнего аргумента условие во вложенном методе может стать ложным. */
        public static boolean reachable(Path path, Expression use) {
            Expression current = use;
            for (int step = 0; path != null && step < MAX_DEPTH; step++) {
                Node method = Nodes.invocationOwner(current).orElse(null);
                MethodCallExpr site = invocation(path, method);
                if (site == null) {
                    return true;
                }
                if (!facts(path, method).reachable(current, method)) {
                    return false;
                }
                current = site;
            }
            return path == null;
        }

        public static ArgumentFacts facts(Path path, Node method) {
            return facts(path, method, MAX_DEPTH);
        }

        public static ArgumentFacts facts(Path path, Node method, int remaining) {
            MethodCallExpr call = invocation(path, method);
            if (remaining <= 0 || call == null || !(method instanceof MethodDeclaration target)) {
                return new ArgumentFacts();
            }
            Node caller = Nodes.invocationOwner(call).orElse(null);
            return facts(path, caller, remaining - 1).invoke(call, target);
        }
    }

    public LocalDefinitions locals(Expression value) {
        Node owner = Nodes.enclosingCallable(value).orElse(value);
        return definitions.computeIfAbsent(owner, LocalDefinitions::new);
    }

    public final class Search {
        private int remaining = MAX_STEPS;
        private boolean needsCaller;

        public boolean needsCaller() {
            return needsCaller;
        }

        public Origin source(Expression input, Path path, int depth) {
            if (--remaining < 0 || depth > MAX_DEPTH) {
                return null;
            }
            Expression value = Nodes.unwrap(input);
            if (value.isCastExpr()) {
                return source(value.asCastExpr().getExpression(), path, depth + 1);
            }
            if (value instanceof ObjectCreationExpr object) {
                return origin(object, StreamSources.created(object));
            }
            if (value instanceof MethodCallExpr call) {
                return method(call, path, depth + 1);
            }
            if (value instanceof ConditionalExpr choice) {
                ArgumentFacts facts = Path.facts(path, Nodes.invocationOwner(value).orElse(null));
                Boolean result = facts.condition(choice.getCondition()).orElse(null);
                if (result != null) {
                    return source(result ? choice.getThenExpr() : choice.getElseExpr(), path, depth + 1);
                }
            }
            Node declaration = LocalTypes.findDeclaration(value).orElse(null);
            if (declaration instanceof Parameter parameter && !ConstantValues.isReassigned(parameter)) {
                return parameter(parameter, path, depth + 1);
            }
            if (declaration instanceof VariableDeclarator field && field.getParentNode().orElse(null)
                    instanceof FieldDeclaration owner && owner.isFinal() && field.getInitializer().isEmpty()) {
                return field(field, value, path, depth + 1);
            }
            if (path != null && declaration != null && ConstantValues.isReassigned(declaration)) {
                Node method = Nodes.invocationOwner(value).orElse(null);
                if (method != null && Path.invocation(path, method) != null) {
                    LocalDefinitions bound = new LocalDefinitions(method, Path.facts(path, method));
                    return common(bound.alternatives(value), path, depth + 1);
                }
            }
            return common(locals(value).alternatives(value), path, depth + 1);
        }

        public Origin origin(Expression value, Kind kind) {
            return kind == null ? null : new Origin(value, kind);
        }

        public Origin common(List<Expression> choices, Path path, int depth) {
            if (choices.size() > 1) {
                needsCaller = true;
            }
            Origin found = null;
            for (Expression choice : choices) {
                if (Nodes.unwrap(choice).isNullLiteralExpr()) {
                    continue;
                }
                Origin candidate = source(choice, path, depth);
                if (candidate == null || found != null && found.kind() != candidate.kind()) {
                    return null;
                }
                if (found == null) {
                    found = candidate;
                }
            }
            return found;
        }

        public Origin parameter(Parameter parameter, Path path, int depth) {
            if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method) || parameter.isVarArgs()) {
                return null;
            }
            MethodCallExpr site = Path.invocation(path, method);
            if (site == null) {
                needsCaller = true;
                return null;
            }
            int position = method.getParameters().indexOf(parameter);
            return position >= 0 && position < site.getArguments().size()
                    ? source(site.getArgument(position), path.leave(method), depth) : null;
        }

        public Origin field(VariableDeclarator field, Expression usage, Path path, int depth) {
            MethodCallExpr site = Path.invocation(path, Nodes.invocationOwner(usage).orElse(null));
            if (site == null) {
                needsCaller = true;
                return null;
            }
            if (site.getScope().isEmpty() || !(field.getParentNode().flatMap(Node::getParentNode)
                    .orElse(null) instanceof TypeDeclaration<?> owner)) {
                return null;
            }
            Expression receiver = site.getScope().get();
            Expression value = locals(receiver).source(receiver);
            if (!(value instanceof ObjectCreationExpr object) || object.getAnonymousClassBody().isPresent()
                    || !object.getType().getNameAsString().equals(owner.getNameAsString())) {
                return null;
            }
            int index = fields.of(object, owner).getOrDefault(field.getNameAsString(), -1);
            return index >= 0 && index < object.getArguments().size() ? source(object.getArgument(index), path, depth) : null;
        }

        public Origin method(MethodCallExpr call, Path path, int depth) {
            Kind factory = StreamSources.factory(call);
            if (factory != null) {
                return origin(call, factory);
            }
            if (StreamSources.channelAdapter(call)) {
                Origin channel = source(call.getArgument(0), path, depth);
                if (channel != null && channel.kind() == Kind.CHANNEL) {
                    return origin(call, call.getNameAsString().equals("newInputStream") ? Kind.INPUT : Kind.OUTPUT);
                }
                return null;
            }
            if (call.getNameAsString().equals("getChannel") && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                Origin stream = source(call.getScope().get(), path, depth);
                return stream != null && (stream.kind().rawFileStream() || stream.kind() == Kind.RANDOM)
                        ? origin(call, Kind.CHANNEL) : null;
            }
            List<MethodDeclaration> targets = graph.targetsOf(call);
            if (targets.isEmpty()) {
                return origin(call, StreamSources.remote(call));
            }
            if (targets.size() != 1 || Path.invocation(path, targets.getFirst()) != null) {
                return null;
            }
            MethodDeclaration target = targets.getFirst();
            Path entered = new Path(target, call, path);
            ArgumentFacts facts = Path.facts(entered, target);
            List<Expression> returns = target.findAll(ReturnStmt.class).stream()
                    .filter(exit -> Nodes.invocationOwner(exit).orElse(null) == target
                            && !Nodes.isInNestedScope(exit, target) && facts.reachable(exit, target))
                    .flatMap(exit -> exit.getExpression().stream()).toList();
            return common(returns, entered, depth);
        }
    }
}
