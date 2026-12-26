package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Находит цели рефлексивного вызова или регистрации по реальному владельцу.
 * Чтение имён, вывод списка и подсчёт методов не создают рёбер графа вызовов.
 */
public final class ReflectiveMethodUses {
    private static final Set<String> REGISTRATIONS = Set.of("registerFunction", "setVariable", "put", "putIfAbsent");

    private ReflectiveMethodUses() {
    }

    public static boolean enumeratesMethods(MethodCallExpr call) {
        String name = call.getNameAsString();
        return ("getMethods".equals(name) || "getDeclaredMethods".equals(name))
                && call.getArguments().isEmpty() && call.getScope().isPresent();
    }

    public static List<MethodDeclaration> targets(MethodCallExpr call, ProjectClasses classes) {
        Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
        if (receiver != null && receiver.isNameExpr()) {
            receiver = LocalTypes.stableLocal(receiver).flatMap(variable -> variable.getInitializer())
                    .map(Nodes::unwrap).orElse(null);
        }
        if (!(receiver instanceof ClassExpr literal) || !(literal.getType() instanceof ClassOrInterfaceType type)) {
            return List.of();
        }
        ClassOrInterfaceDeclaration owner = classes.resolve(type).orElse(null);
        if (owner == null) {
            return List.of();
        }
        Optional<Predicate<MethodDeclaration>> selection = selection(call);
        if (selection.isEmpty()) {
            return List.of();
        }
        if ("getDeclaredMethods".equals(call.getNameAsString())) {
            return owner.getMethods().stream().filter(selection.get()).toList();
        }
        return publicMethods(owner, classes).stream().filter(selection.get()).toList();
    }

    private static List<MethodDeclaration> publicMethods(ClassOrInterfaceDeclaration root, ProjectClasses classes) {
        Deque<ClassOrInterfaceDeclaration> queue = new ArrayDeque<>();
        Set<ClassOrInterfaceDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<MethodDeclaration> candidates = new ArrayList<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            ClassOrInterfaceDeclaration current = queue.removeFirst();
            if (!seen.add(current)) {
                continue;
            }
            for (MethodDeclaration method : current.getMethods()) {
                if (method.isPublic() && (current == root || !current.isInterface() || !method.isStatic())) {
                    candidates.add(method);
                }
            }
            current.getExtendedTypes().forEach(parent -> classes.resolve(parent).ifPresent(queue::addLast));
            current.getImplementedTypes().forEach(parent -> classes.resolve(parent).ifPresent(queue::addLast));
        }
        return candidates;
    }

    private static Optional<Predicate<MethodDeclaration>> selection(MethodCallExpr call) {
        Node source = outerExpression(call);
        Node parent = source.getParentNode().orElse(null);
        if (parent instanceof ForEachStmt loop && loop.getIterable() == source) {
            return dispatched(loop.getBody(), loop.getVariable().getVariable(0).getNameAsString());
        }
        if (!(parent instanceof MethodCallExpr stream) || stream.getArguments().size() != 1
                || stream.getArgument(0) != source || !streamOfMethods(stream)) {
            return Optional.empty();
        }
        Node previous = outerExpression(stream);
        Predicate<MethodDeclaration> filter = method -> true;
        while (previous.getParentNode().orElse(null) instanceof MethodCallExpr next
                && next.getScope().orElse(null) == previous && next.getArguments().size() == 1) {
            Expression argument = Nodes.unwrap(next.getArgument(0));
            String operation = next.getNameAsString();
            if ("filter".equals(operation)) {
                Optional<Predicate<MethodDeclaration>> part = ReflectiveMethodFilter.lambda(argument);
                if (part.isEmpty()) {
                    return Optional.empty();
                }
                filter = filter.and(part.get());
            } else if ("collect".equals(operation) && indexesMethods(argument)
                    && !(outerExpression(next).getParentNode().orElse(null) instanceof ExpressionStmt)) {
                return Optional.of(filter);
            } else if (("forEach".equals(operation) || "forEachOrdered".equals(operation))
                    && argument instanceof LambdaExpr lambda && lambda.getParameters().size() == 1) {
                return dispatched(lambda.getBody(), lambda.getParameter(0).getNameAsString()).map(filter::and);
            } else {
                return Optional.empty();
            }
            previous = outerExpression(next);
        }
        return Optional.empty();
    }

    private static Node outerExpression(Node value) {
        Node node = value;
        while (node.getParentNode().orElse(null) instanceof EnclosedExpr parentheses) {
            node = parentheses;
        }
        return node;
    }

    private static boolean streamOfMethods(MethodCallExpr call) {
        return libraryMethod(call, "java.util.Arrays", "stream")
                || libraryMethod(call, "java.util.stream.Stream", "of");
    }

    private static boolean libraryMethod(MethodCallExpr call, String owner, String name) {
        if (!call.getNameAsString().equals(name)) {
            return false;
        }
        if (call.getScope().isEmpty()) {
            return call.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                    .anyMatch(item -> item.isStatic() && (item.isAsterisk()
                            ? item.getNameAsString().equals(owner)
                            : item.getNameAsString().equals(owner + "." + name)));
        }
        String scope = call.getScope().get().toString();
        if (scope.equals(owner)) {
            return true;
        }
        if (!scope.equals(owner.substring(owner.lastIndexOf('.') + 1))) {
            return false;
        }
        return call.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> !item.isAsterisk() && item.getName().getIdentifier().equals(scope)
                        && !item.getNameAsString().equals(owner));
    }

    private static boolean indexesMethods(Expression argument) {
        if (!(argument instanceof MethodCallExpr collector) || collector.getArguments().size() < 2
                || !(libraryMethod(collector, "java.util.stream.Collectors", "toMap")
                || libraryMethod(collector, "java.util.stream.Collectors", "toConcurrentMap")
                || libraryMethod(collector, "java.util.stream.Collectors", "toUnmodifiableMap"))) {
            return false;
        }
        Expression key = Nodes.unwrap(collector.getArgument(0));
        Expression value = Nodes.unwrap(collector.getArgument(1));
        boolean byName = (key instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("getName"))
                || mapsMethod(key, true);
        return byName && (value instanceof MethodCallExpr identity && identity.getArguments().isEmpty()
                && libraryMethod(identity, "java.util.function.Function", "identity") || mapsMethod(value, false));
    }

    private static boolean mapsMethod(Expression function, boolean name) {
        if (!(function instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return false;
        }
        ReflectiveMethodFilter binding = new ReflectiveMethodFilter(lambda.getParameter(0).getNameAsString());
        return lambda.getExpressionBody().map(Nodes::unwrap)
                .filter(expression -> name ? binding.reads(expression, "getName") : binding.refersToMethod(expression))
                .isPresent();
    }

    private static Optional<Predicate<MethodDeclaration>> dispatched(Node body, String parameter) {
        ReflectiveMethodFilter binding = new ReflectiveMethodFilter(parameter);
        Optional<Predicate<MethodDeclaration>> accepted = Optional.empty();
        for (MethodCallExpr action : body.findAll(MethodCallExpr.class)) {
            if (Nodes.isInNestedScope(action, body) || !dispatches(action, binding)
                    || ConstantValues.isUnreachable(action, body)) {
                continue;
            }
            Optional<Predicate<MethodDeclaration>> current = guards(body, action, binding);
            if (current.isPresent()) {
                accepted = accepted.isPresent() ? Optional.of(accepted.get().or(current.get())) : current;
            }
        }
        return accepted;
    }

    private static boolean dispatches(MethodCallExpr action, ReflectiveMethodFilter binding) {
        if (action.getNameAsString().equals("invoke")) {
            return action.getScope().map(binding::refersToMethod).orElse(false);
        }
        return REGISTRATIONS.contains(action.getNameAsString()) && action.getArguments().size() == 2
                && binding.reads(action.getArgument(0), "getName") && binding.refersToMethod(action.getArgument(1));
    }

    private static Optional<Predicate<MethodDeclaration>> guards(Node body, Node action,
                                                                ReflectiveMethodFilter binding) {
        Predicate<MethodDeclaration> guards = method -> true;
        for (Node node = action; node != body && node != null; node = node.getParentNode().orElse(null)) {
            if (!(node.getParentNode().orElse(null) instanceof IfStmt branch)) {
                continue;
            }
            Optional<Predicate<MethodDeclaration>> condition = binding.parse(branch.getCondition());
            if (condition.isEmpty()) {
                return Optional.empty();
            }
            guards = guards.and(branch.getThenStmt() == node ? condition.get() : condition.get().negate());
        }
        return Optional.of(guards);
    }
}
