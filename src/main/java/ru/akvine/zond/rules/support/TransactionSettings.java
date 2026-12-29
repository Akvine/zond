package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import ru.akvine.zond.rules.support.TransactionTemplates.Propagation;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Восстанавливает режим экземпляра TransactionTemplate на момент выполнения или копирования настроек. */
public final class TransactionSettings {
    private static final int LIMIT = 12;
    private static final String SUPPORT = "org.springframework.transaction.support.";
    private final Map<Node, ReachingDefinitions> methods = new IdentityHashMap<>();
    private final Map<Expression, Node> instances = new IdentityHashMap<>();
    private final List<MethodCallExpr> settings;

    public TransactionSettings(List<MethodCallExpr> settings) {
        this.settings = settings;
    }

    public Propagation at(MethodCallExpr callback) {
        if (callback.getScope().isEmpty() || callback.getBegin().isEmpty()) {
            return Propagation.ACTIVE;
        }
        return mode(callback.getScope().orElseThrow(), callback, 0);
    }

    public Propagation mode(Expression receiver, Node at, int depth) {
        if (depth >= LIMIT) {
            return Propagation.UNKNOWN;
        }
        Node instance = instance(receiver);
        Propagation current = initial(instance, depth);
        for (MethodCallExpr setter : settings) {
            if (setter.getEnd().isEmpty() || at.getBegin().isEmpty()
                    || !setter.getEnd().get().isBefore(at.getBegin().get())
                    || !sameInstance(instance, setter.getScope().orElseThrow())
                    || Branches.areExclusive(setter, at)) {
                continue;
            }
            Propagation value = read(setter.getArgument(0));
            current = current != value && Branches.isConditionalBefore(setter, at) ? Propagation.UNKNOWN : value;
        }
        return current;
    }

    public boolean sameInstance(Node original, Expression value) {
        Node candidate = instance(value);
        return original == candidate || original instanceof NameExpr name && name.equals(candidate)
                && LocalTypes.findDeclaration(name).isEmpty() && LocalTypes.findDeclaration(value).isEmpty();
    }

    public Node instance(Expression value) {
        return instances.computeIfAbsent(value, this::resolve);
    }

    public Node resolve(Expression value) {
        Expression current = Nodes.unwrap(value);
        for (int i = 0; i < LIMIT; i++) {
            if (current instanceof ObjectCreationExpr) {
                return current;
            }
            Node declaration = LocalTypes.findDeclaration(current).orElse(null);
            if (!(declaration instanceof VariableDeclarator variable)) {
                return declaration == null ? current : declaration;
            }
            if (!(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
                return variable;
            }
            Expression initial = variable.getInitializer().orElse(null);
            if (current instanceof NameExpr name && ConstantValues.isReassigned(variable)) {
                Set<Node> sources = Nodes.enclosingCallable(name)
                        .flatMap(method -> methods.computeIfAbsent(method, ReachingDefinitions::of).definitionsOf(name))
                        .orElse(Set.of());
                if (sources.size() != 1) {
                    return name;
                }
                Node write = sources.iterator().next();
                if (write instanceof AssignExpr assignment) {
                    initial = assignment.getValue();
                }
            }
            if (initial == null) {
                return variable;
            }
            current = Nodes.unwrap(initial);
        }
        return current;
    }

    public Propagation initial(Node instance, int depth) {
        if (instance instanceof NameExpr name && LocalTypes.findDeclaration(name).isPresent()) {
            return Propagation.UNKNOWN;
        }
        if (!(instance instanceof ObjectCreationExpr creation)) {
            return Propagation.ACTIVE;
        }
        if (creation.getArguments().size() == 2 && LibraryTypes.compatible(creation.getType(), SUPPORT + "TransactionTemplate")) {
            return mode(creation.getArgument(1), creation, depth + 1);
        }
        if (creation.getArguments().size() == 1
                && LibraryTypes.compatible(creation.getType(), SUPPORT + "DefaultTransactionDefinition")) {
            Expression argument = creation.getArgument(0);
            Propagation value = read(argument);
            if (value != Propagation.UNKNOWN) {
                return value;
            }
            if (instance(argument) instanceof ObjectCreationExpr) {
                return mode(argument, creation, depth + 1);
            }
            return Propagation.UNKNOWN;
        }
        return Propagation.ACTIVE;
    }

    public static Propagation read(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("value")
                && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            Expression mode = LocalTypes.initialExpression(call.getScope().get());
            if (mode.isFieldAccessExpr() && mode.asFieldAccessExpr().getScope().toString().endsWith("Propagation")) {
                return byName("PROPAGATION_" + mode.asFieldAccessExpr().getNameAsString());
            }
        }
        Object constant = ConstantValues.evaluate(value).orElse(null);
        if (constant instanceof String text) {
            return byName(text);
        }
        if (constant instanceof Number number) {
            return switch (number.intValue()) {
                case 0, 2, 3, 6 -> Propagation.ACTIVE;
                case 1 -> Propagation.SUPPORTS;
                case 4, 5 -> Propagation.SUSPENDED;
                default -> Propagation.UNKNOWN;
            };
        }
        String name = value.isNameExpr() ? value.asNameExpr().getNameAsString()
                : value.isFieldAccessExpr() ? value.asFieldAccessExpr().getNameAsString() : "";
        return byName(name);
    }

    public static Propagation byName(String name) {
        return switch (name) {
            case "PROPAGATION_NEVER", "PROPAGATION_NOT_SUPPORTED" -> Propagation.SUSPENDED;
            case "PROPAGATION_SUPPORTS" -> Propagation.SUPPORTS;
            case "PROPAGATION_REQUIRED", "PROPAGATION_REQUIRES_NEW", "PROPAGATION_NESTED",
                    "PROPAGATION_MANDATORY" -> Propagation.ACTIVE;
            default -> Propagation.UNKNOWN;
        };
    }
}
