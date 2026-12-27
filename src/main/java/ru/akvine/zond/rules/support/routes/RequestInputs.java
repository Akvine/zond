package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PropertyAccess;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Имена и поля, через которые значение дошло до разбора. Изменяемые псевдонимы не раскрываем. */
public record RequestInputs(Set<Input> values) {
    private static final int DEPTH = 6;
    private static final Pattern MAPPER = Pattern.compile("^(?:map|convert|copy|to|from|build)(?:[A-Z].*)?$");

    public record Input(String name, String property) {
        public boolean accepts(Input argument) {
            return name.equals(argument.name) && (argument.property.isEmpty() || property.equals(argument.property));
        }
    }

    public RequestInputs {
        values = Set.copyOf(values);
    }

    public static RequestInputs of(Expression source, CallGraph graph) {
        Set<Input> inputs = new HashSet<>();
        follow(source, "", inputs, graph, DEPTH);
        return new RequestInputs(inputs);
    }

    public RequestInputs caller(MethodCallExpr site, MethodDeclaration method, CallGraph graph) {
        Set<Input> inputs = new HashSet<>();
        int count = Math.min(site.getArguments().size(), method.getParameters().size());
        for (int index = 0; index < count; index++) {
            for (Input input : values) {
                if (method.getParameter(index).getNameAsString().equals(input.name())) {
                    follow(site.getArgument(index), input.property(), inputs, graph, DEPTH);
                }
            }
        }
        return new RequestInputs(inputs);
    }

    public Set<String> matchingArguments(MethodCallExpr check, CallGraph graph) {
        Set<String> matches = new HashSet<>();
        for (Expression argument : check.getArguments()) {
            for (Input candidate : of(argument, graph).values()) {
                if (values.stream().anyMatch(input -> input.accepts(candidate))) {
                    matches.add(candidate.name());
                }
            }
        }
        return matches;
    }

    private static void follow(Expression expression, String property, Set<Input> result,
                               CallGraph graph, int depth) {
        if (depth == 0) {
            return;
        }
        Expression current = Nodes.unwrap(expression);
        if (current instanceof NameExpr name) {
            result.add(new Input(name.getNameAsString(), property));
            Node declaration = LocalTypes.findDeclaration(name).orElse(null);
            if (declaration instanceof VariableDeclarator local && !ConstantValues.isReassigned(local)) {
                local.getInitializer().ifPresent(value -> follow(value, property, result, graph, depth - 1));
            } else if (declaration instanceof Parameter parameter
                    && parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda
                    && lambda.getParentNode().orElse(null) instanceof MethodCallExpr operation) {
                operation.getScope().ifPresent(stream -> follow(stream, property, result, graph, depth - 1));
            }
        } else if (current instanceof MethodCallExpr call) {
            if (MAPPER.matcher(call.getNameAsString()).matches() && !call.getArguments().isEmpty()) {
                mappedArgument(call, property, graph).ifPresent(value -> follow(value, property, result, graph, depth - 1));
            } else {
                String member = property.isEmpty() ? PropertyAccess.readProperty(call).orElse("") : property;
                call.getScope().ifPresent(scope -> follow(scope, member, result, graph, depth - 1));
            }
        } else if (current.isFieldAccessExpr()) {
            follow(current.asFieldAccessExpr().getScope(), current.asFieldAccessExpr().getNameAsString(),
                    result, graph, depth - 1);
        } else if (current.isCastExpr()) {
            follow(current.asCastExpr().getExpression(), property, result, graph, depth - 1);
        } else if (current.isArrayAccessExpr()) {
            follow(current.asArrayAccessExpr().getName(), property, result, graph, depth - 1);
        }
    }

    // В convert(login, request) выбираем параметр, у которого прочитано соответствующее поле.
    private static Optional<Expression> mappedArgument(MethodCallExpr call, String property, CallGraph graph) {
        if (call.getArguments().size() == 1) {
            return Optional.of(call.getArgument(0));
        }
        if (property.isEmpty()) {
            return Optional.empty();
        }
        Set<Integer> candidates = new HashSet<>();
        for (MethodDeclaration target : graph.targetsOf(call)) {
            for (MethodCallExpr read : target.findAll(MethodCallExpr.class)) {
                if (PropertyAccess.readProperty(read).filter(property::equals).isEmpty()) {
                    continue;
                }
                read.getScope().flatMap(LocalTypes::findDeclaration).filter(Parameter.class::isInstance)
                        .map(target.getParameters()::indexOf).filter(index -> index >= 0 && index < call.getArguments().size())
                        .ifPresent(candidates::add);
            }
        }
        return candidates.size() == 1 ? Optional.of(call.getArgument(candidates.iterator().next())) : Optional.empty();
    }
}
