package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Отличает локальное имя от объекта. Параметр лямбды можно переназначить, но его исходное значение пришло извне. */
public final class PeekScope {
    private static final int MAX_ALIASES = 12;
    private static final Set<String> VIEWS = Set.of("subList", "reversed", "keySet", "entrySet", "values",
            "iterator", "listIterator", "descendingIterator");
    private final Set<Node> localObjects = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Parameter, Expression> callbacks = new IdentityHashMap<>();
    private final LocalDefinitions definitions;
    private final CallGraph graph;
    private final boolean localReceiver;
    private final ProjectClasses classes;
    private final Node allocationScope;
    public final Node owner;
    public final ArgumentFacts facts;

    public PeekScope(Node owner, CallGraph graph, ArgumentFacts facts, boolean localReceiver) {
        this(owner, graph, facts, localReceiver, owner);
    }

    public PeekScope(Node owner, CallGraph graph, ArgumentFacts facts, boolean localReceiver, Node allocationScope) {
        this.owner = owner;
        this.classes = graph.classes();
        this.allocationScope = allocationScope;
        this.graph = graph;
        this.facts = facts;
        this.localReceiver = localReceiver;
        this.definitions = new LocalDefinitions(owner);
    }

    public PeekScope nested(LambdaExpr lambda, boolean localInput) {
        boolean inside = Nodes.isInside(lambda, allocationScope);
        PeekScope scope = new PeekScope(lambda, graph, facts, inside && localReceiver, inside ? allocationScope : lambda);
        if (inside) {
            scope.localObjects.addAll(localObjects);
            scope.callbacks.putAll(callbacks);
        }
        scope.allowLocalElement(lambda.getParameters(), localInput);
        return scope;
    }

    public PeekScope invoke(MethodCallExpr site, MethodDeclaration target) {
        boolean local = !target.isStatic() && local(site.getScope().orElse(null));
        PeekScope nested = new PeekScope(target, graph, facts.invoke(site, target), local);
        bind(nested, target.getParameters(), site.getArguments());
        return nested;
    }

    public PeekScope create(ConstructorDeclaration target, List<Expression> args) {
        PeekScope nested = new PeekScope(target, graph, new ArgumentFacts(), true);
        bind(nested, target.getParameters(), args);
        return nested;
    }

    public void bind(PeekScope nested, List<Parameter> parameters, List<Expression> inputs) {
        for (int i = 0; i < inputs.size() && i < parameters.size(); i++) {
            Parameter parameter = parameters.get(i);
            if (parameter.isVarArgs()) {
                break;
            }
            Expression argument = inputs.get(i);
            if (local(argument)) {
                nested.localObjects.add(parameter);
            }
            Expression action = callback(argument);
            if (action.isLambdaExpr() || action.isMethodReferenceExpr() || action.isMethodCallExpr()) {
                nested.callbacks.put(parameter, action);
            }
            if (nested.owner instanceof ConstructorDeclaration) {
                facts.constant(argument).ifPresent(value -> nested.facts.bind(parameter, value));
            }
        }
    }

    public Expression callback(Expression input) {
        Expression action = definitions.source(input);
        if (!callbacks.isEmpty() && action.isNameExpr()
                && LocalTypes.findDeclaration(action).orElse(null) instanceof Parameter parameter) {
            return callbacks.getOrDefault(parameter, action);
        }
        return action;
    }

    public void allowLocalElement(List<Parameter> parameters, boolean local) {
        if (local && parameters.size() == 1) {
            localObjects.add(parameters.getFirst());
        }
    }

    public boolean localElement(Expression receiver) {
        Expression origin = LocalTypes.initialExpression(receiver);
        if (!(origin instanceof MethodCallExpr call) || call.getArguments().size() != 1
                || !call.getNameAsString().equals("of")) {
            return false;
        }
        return (LibrarySymbols.on(call, "java.util.stream.Stream") || LibrarySymbols.on(call, "java.util.Optional")
                || LibrarySymbols.on(call, "java.util.List") || LibrarySymbols.on(call, "java.util.Set"))
                && local(call.getArgument(0));
    }

    public boolean writesOutside(Expression target) {
        Expression current = Nodes.unwrap(target);
        if (current.isNameExpr()) {
            Node declaration = LocalTypes.findDeclaration(current).orElse(null);
            if (declaration == null) {
                return true;
            }
            if (declaration.getParentNode().orElse(null) instanceof FieldDeclaration field) {
                return field.isStatic() || !localReceiver;
            }
            return !Nodes.isInside(declaration, owner);
        }
        if (current.isArrayAccessExpr()) {
            return !local(current.asArrayAccessExpr().getName());
        }
        if (current.isFieldAccessExpr()) {
            VariableDeclarator member = PeekObjects.member(current.asFieldAccessExpr(), classes);
            if (member != null && member.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isStatic()) {
                return true;
            }
            return !local(current.asFieldAccessExpr().getScope());
        }
        return true;
    }

    public boolean localReference(MethodReferenceExpr reference) {
        String name = MethodReferences.receiverName(reference);
        if (name.isEmpty()) {
            return reference.getScope().isThisExpr() && localReceiver;
        }
        Node declared = LocalTypes.findDeclaration(reference, name).orElse(null);
        if (declared instanceof VariableDeclarator variable && !ConstantValues.isReassigned(variable)) {
            return variable.getInitializer().filter(this::local).isPresent();
        }
        return localObjects.contains(declared);
    }

    public boolean local(Expression input) {
        return local(input, 0);
    }

    public boolean local(Expression input, int depth) {
        if (input == null || input.isThisExpr() || input.isSuperExpr()) {
            return localReceiver;
        }
        if (depth >= MAX_ALIASES) {
            return false;
        }
        Expression current = Nodes.unwrap(input);
        if (current.isCastExpr()) {
            return local(current.asCastExpr().getExpression(), depth + 1);
        }
        if (PeekObjects.allocated(current)) {
            return Nodes.isInside(current, allocationScope);
        }
        if (current.isFieldAccessExpr() && local(current.asFieldAccessExpr().getScope(), depth + 1)) {
            return PeekObjects.initializedHere(current.asFieldAccessExpr(), classes);
        }
        if (current instanceof MethodCallExpr call) {
            if (PeekObjects.copied(call, classes)) {
                return Nodes.isInside(current, allocationScope);
            }
            Expression receiver = call.getScope().orElse(null);
            return VIEWS.contains(call.getNameAsString()) && local(receiver, depth + 1)
                    || localReturn(call, depth + 1);
        }
        Expression source = definitions.source(current);
        if (source != current) {
            return local(source, depth + 1);
        }
        return current.isNameExpr() && localObjects.contains(LocalTypes.findDeclaration(current).orElse(null));
    }

    public boolean localReturn(MethodCallExpr call, int depth) {
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.size() != 1 || targets.getFirst().getBody().isEmpty()) {
            return false;
        }
        MethodDeclaration method = targets.getFirst();
        ArgumentFacts bindings = facts.invoke(call, method);
        LocalDefinitions definitions = new LocalDefinitions(method);
        boolean returned = false;
        for (ReturnStmt exit : method.findAll(ReturnStmt.class)) {
            if (Nodes.isInNestedScope(exit, method) || !bindings.reachable(exit, method)) {
                continue;
            }
            Expression value = exit.getExpression().map(definitions::source).orElse(null);
            if (value == null || !localReturnValue(value, method, call, depth)) {
                return false;
            }
            returned = true;
        }
        return returned;
    }

    public boolean localReturnValue(Expression value, MethodDeclaration method, MethodCallExpr call, int depth) {
        if (value.isThisExpr()) {
            return local(call.getScope().orElse(null), depth);
        }
        if (PeekObjects.allocated(value) || value.isMethodCallExpr() && PeekObjects.copied(value.asMethodCallExpr(), classes)) {
            return true;
        }
        if (!value.isNameExpr() || !(LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter)
                || ConstantValues.isReassigned(parameter)) {
            return false;
        }
        for (int i = 0; i < method.getParameters().size() && i < call.getArguments().size(); i++) {
            if (method.getParameter(i) == parameter) {
                return local(call.getArgument(i), depth);
            }
        }
        return false;
    }
}
