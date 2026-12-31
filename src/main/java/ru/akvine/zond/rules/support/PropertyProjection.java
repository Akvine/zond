package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;

import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Передача одного свойства через конструктор, сеттер или цепочку построителя. */
public final class PropertyProjection {
    private final ConstructorFields constructors = new ConstructorFields(new PersistenceAccessors());
    private final Function<ObjectCreationExpr, TypeDeclaration<?>> resolver;

    public PropertyProjection(ProjectClasses classes) {
        this.resolver = creation -> classes.resolveType(creation.getType()).orElse(null);
    }

    public PropertyProjection() {
        this.resolver = creation -> ProjectDeclarations.of(creation)
                .find(creation.getType().getNameWithScope(), creation).orElse(null);
    }

    public record Component(Expression value, int consumed) {
    }

    public Component component(ObjectCreationExpr creation, List<String> path) {
        TypeDeclaration<?> type = resolver.apply(creation);
        if (type == null || path.isEmpty()) {
            return null;
        }
        String property = path.getFirst();
        Integer index = constructors.of(creation, type).get(property);
        if (index != null && index >= 0 && index < creation.getArguments().size()) {
            return new Component(creation.getArgument(index), 1);
        }
        if (path.size() == 1) {
            return null;
        }
        ConstructorDeclaration constructor = ConstructorSelection.choose(type.getConstructors(), creation.getArguments()).orElse(null);
        if (constructor == null) {
            return null;
        }
        ObjectCreationExpr nested = null;
        for (Statement statement : constructor.getBody().getStatements()) {
            if (!(statement instanceof ExpressionStmt action) || !(action.getExpression() instanceof AssignExpr assignment)
                    || assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                return null;
            }
            if (PersistenceAccessors.field(assignment.getTarget()).filter(property::equals).isPresent()) {
                nested = assignment.getValue().toObjectCreationExpr().orElse(null);
            }
        }
        if (nested == null) {
            return null;
        }
        Component inner = component(nested, path.subList(1, path.size()));
        if (inner == null || !(LocalTypes.findDeclaration(inner.value()).orElse(null) instanceof Parameter source)
                || ConstantValues.isReassigned(source)) {
            return null;
        }
        int position = constructor.getParameters().indexOf(source);
        return position < 0 || position >= creation.getArguments().size() ? null
                : new Component(creation.getArgument(position), 1 + inner.consumed());
    }

    public static boolean setter(MethodCallExpr call, String property) {
        return call.getArguments().size() == 1 && PropertyAccess.writtenProperty(call.getNameAsString()).equals(property);
    }

    public static boolean chain(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return false;
        }
        Expression current = call;
        for (int step = 0; step < 20 && current instanceof MethodCallExpr member; step++) {
            if (member.getNameAsString().equals("builder") && member.getArguments().isEmpty()) {
                return true;
            }
            if (member.getScope().isEmpty() || member.getArguments().size() != 1
                    && !(member.getArguments().isEmpty() && member.getNameAsString().equals("build"))) {
                return false;
            }
            current = member.getScope().get();
        }
        return current instanceof ObjectCreationExpr || call.getNameAsString().startsWith("set");
    }

    public static List<Expression> writes(Expression receiver, String property) {
        Node root = LocalTypes.aliasRoot(receiver).orElse(null);
        Node scope = Nodes.enclosingCallable(receiver).orElse(null);
        if (root == null || scope == null || !Nodes.isInside(root, scope)) {
            return List.of();
        }
        List<Expression> writes = new ArrayList<>();
        for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
            if (setter(call, property) && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == root
                    && visible(call, receiver, scope)) {
                writes.add(call.getArgument(0));
            }
        }
        for (AssignExpr assignment : scope.findAll(AssignExpr.class)) {
            if (assignment.getOperator() == AssignExpr.Operator.ASSIGN
                    && assignment.getTarget() instanceof FieldAccessExpr access && access.getNameAsString().equals(property)
                    && LocalTypes.aliasRoot(access.getScope()).orElse(null) == root && visible(assignment, receiver, scope)) {
                writes.add(assignment.getValue());
            }
        }
        writes.sort((first, second) -> second.getEnd().orElseThrow().compareTo(first.getEnd().orElseThrow()));
        return writes;
    }

    public static boolean visible(Expression write, Expression read, Node scope) {
        return Evidence.before(write, read) && !Nodes.isInNestedScope(write, scope)
                && !Branches.areExclusive(write, read) && !ConstantValues.isUnreachable(write, scope);
    }

    public static String getter(MethodCallExpr call, MethodDeclaration target, CallGraph graph, int depth) {
        if (depth >= 8) {
            return null;
        }
        String fallback = PropertyAccess.readProperty(call).orElse(call.getNameAsString());
        if (target == null || target.getBody().isEmpty()) {
            return fallback;
        }
        List<Expression> expressions = InvocationFrame.returns(target);
        if (expressions.size() == 1) {
            Expression value = LocalTypes.initialExpression(expressions.getFirst());
            for (int step = 0; step < 8 && value instanceof MethodCallExpr nested; step++) {
                if (PageBounds.limited(nested)) {
                    return null;
                }
                if (nested.getArguments().isEmpty() && nested.getScope().filter(scope -> !scope.isThisExpr()).isEmpty()) {
                    List<MethodDeclaration> targets = graph.targetsOf(nested);
                    return getter(nested, targets.size() == 1 ? targets.getFirst() : null, graph, depth + 1);
                }
                if (!(JavaApiTypes.isMath(nested)
                        || Evidence.named(nested, "parseInt", "parseLong", "toString", "valueOf"))) {
                    return null;
                }
                List<Expression> inputs = nested.getArguments().stream()
                        .filter(argument -> ConstantValues.evaluate(argument).isEmpty()).toList();
                if (inputs.size() != 1) {
                    return null;
                }
                value = LocalTypes.initialExpression(inputs.getFirst());
            }
            if (value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isThisExpr()) {
                return value.asFieldAccessExpr().getNameAsString();
            }
            if (value.isNameExpr() && LocalTypes.stableLocal(value).isEmpty()) {
                return value.asNameExpr().getNameAsString();
            }
        }
        return null;
    }

    public static List<String> prepend(String name, List<String> path) {
        List<String> names = new ArrayList<>(path.size() + 1);
        names.add(name);
        names.addAll(path);
        return names;
    }

    public static List<String> tail(List<String> path) {
        return path.subList(1, path.size());
    }
}
