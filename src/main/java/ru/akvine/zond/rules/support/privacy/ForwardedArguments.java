package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;


/** Прослеживает аргумент через обёртки. Условия на каждом шаге проверяются от внешнего вызова к чтению. */
public final class ForwardedArguments {
    private static final int MAX_DEPTH = 6;
    private static final int MAX_EDGES = 512;

    public record Hop(Expression site, CallableDeclaration<?> target, Expression read, Parameter parameter) {
        public List<Expression> arguments() {
            return ForwardedArguments.arguments(site);
        }

        public boolean composed() {
            return parameter == null;
        }

        public boolean reaches(ArgumentFacts facts) {
            if (composed()) {
                return facts.reachable(read, target);
            }
            return read == null || InputParameters.of(read, target, facts).stream().anyMatch(input -> input == parameter);
        }

        @Override
        public String toString() {
            return "Hop[composed=" + composed() + "]";
        }
    }

    @FunctionalInterface
    public interface Consumer {
        public void accept(Expression site, Expression input, List<Hop> chain);
    }

    private final Map<MethodDeclaration, List<MethodCallExpr>> calls = new IdentityHashMap<>();
    private final List<SourceFile> sources;
    private final ConstructorInputs constructors;
    private CallGraph.Invocations incoming;

    public ForwardedArguments(List<SourceFile> sources, ConstructorInputs constructors) {
        this.sources = sources;
        this.constructors = constructors;
    }

    public static List<Expression> arguments(Expression site) {
        return site instanceof MethodCallExpr call ? call.getArguments() : site.asObjectCreationExpr().getArguments();
    }

    public List<? extends Expression> callsTo(CallableDeclaration<?> target) {
        if (target instanceof ConstructorDeclaration constructor) {
            return constructors.callsTo(constructor);
        }
        if (!(target instanceof MethodDeclaration method)) {
            return List.of();
        }
        if (incoming == null) {
            incoming = CallGraph.invocations(sources);
        }
        return calls.computeIfAbsent(method, key -> incoming.uniqueCallsTo(key).stream().map(CallGraph.Invocation::site).toList());
    }

    public void trace(Expression input, Consumer consumer) {
        if (!Nodes.unwrap(input).isLiteralExpr()) {
            new Search(consumer).propagate(input);
        }
    }

    public void named(Parameter parameter, Consumer consumer) {
        if (parameter.isVarArgs() || ConstructorInputs.mirrorsField(parameter)
                || !(parameter.getParentNode().orElse(null) instanceof CallableDeclaration<?> target)) {
            return;
        }
        if (target instanceof MethodDeclaration method && method.getBody().isEmpty()) {
            new Search(consumer).follow(target, parameter, null);
            return;
        }
        for (NameExpr read : target.findAll(NameExpr.class)) {
            if (read.getNameAsString().equals(parameter.getNameAsString()) && !writeOnly(read)
                    && LocalTypes.findDeclaration(read).orElse(null) == parameter) {
                trace(read, consumer);
            }
        }
    }

    public static boolean writeOnly(NameExpr name) {
        return name.getParentNode().orElse(null) instanceof AssignExpr assignment
                && assignment.getTarget() == name && assignment.getOperator() == AssignExpr.Operator.ASSIGN;
    }

    public final class Search {
        private final Consumer consumer;
        private final Set<Parameter> path = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<Hop> hops = new ArrayList<>();
        private int remaining = MAX_EDGES;

        public Search(Consumer consumer) {
            this.consumer = consumer;
        }

        public void propagate(Expression input) {
            if (hops.size() >= MAX_DEPTH || remaining <= 0 || input.isLiteralExpr()) {
                return;
            }
            Node boundary = Nodes.enclosingCallable(input).orElse(null);
            if (boundary instanceof CallableDeclaration<?> owner && !owner.getParameters().isEmpty()) {
                List<Parameter> candidates = InputParameters.of(input, owner, new ArgumentFacts());
                for (Parameter parameter : candidates) {
                    follow(owner, parameter, input);
                }
                if (candidates.isEmpty() && ComposedArguments.matches(input, owner)) {
                    compose(owner, input);
                }
            }
        }

        public void compose(CallableDeclaration<?> owner, Expression read) {
            for (Expression site : callsTo(owner)) {
                if (--remaining < 0) {
                    break;
                }
                hops.add(new Hop(site, owner, read, null));
                if (InputPaths.reachable(hops, new ArgumentFacts())) {
                    // Строка образуется из нескольких аргументов. Место передачи — весь вызов.
                    consumer.accept(site, site, hops);
                }
                hops.removeLast();
            }
        }

        public void follow(CallableDeclaration<?> target, Parameter parameter, Expression read) {
            if (!path.add(parameter)) {
                return;
            }
            for (Expression site : callsTo(target)) {
                if (--remaining < 0) {
                    break;
                }
                visit(site, target, parameter, read);
            }
            path.remove(parameter);
        }

        public void visit(Expression site, CallableDeclaration<?> target, Parameter parameter, Expression read) {
            int position = target.getParameters().indexOf(parameter);
            Hop hop = new Hop(site, target, read, parameter);
            if (position < 0 || position >= hop.arguments().size()) {
                return;
            }
            hops.add(hop);
            if (InputPaths.reachable(hops, new ArgumentFacts())) {
                Expression value = hop.arguments().get(position);
                consumer.accept(site, value, hops);
                propagate(value);
            }
            hops.removeLast();
        }
    }
}
