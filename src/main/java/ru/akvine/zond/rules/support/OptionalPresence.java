package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.optional.JupiterInvocations;
import ru.akvine.zond.rules.support.optional.JupiterTestInfo;
import ru.akvine.zond.rules.support.optional.OptionalGetters;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** Привязывает проверку Optional к значению в конкретной точке, включая локальные копии. */
public final class OptionalPresence {
    private static final int LIMIT = 7;
    private static final Set<String> DERIVED = Set.of("map", "filter", "flatMap");

    // Экземпляр живёт только во время проверки одного исходного файла.
    private final Map<Node, ReachingDefinitions> methods = new IdentityHashMap<>();
    private final ElementHistory elements = new ElementHistory();
    private final FieldHistory fields = new FieldHistory();

    private final OptionalGetters getters;
    private final JupiterInvocations callbacks;

    public OptionalPresence() {
        this(null);
    }

    public OptionalPresence(SourceFile file) {
        this(file, new JupiterInvocations(java.util.List.of()));
    }

    public OptionalPresence(SourceFile file, JupiterInvocations callbacks) {
        this.callbacks = callbacks;
        getters = new OptionalGetters(file);
    }

    public ElementHistory elements() {
        return elements;
    }

    public FieldHistory fields() {
        return fields;
    }

    public static Expression checked(Expression expression, boolean truth) {
        if (!(expression instanceof MethodCallExpr call)) {
            return null;
        }
        if (call.getArguments().isEmpty()) {
            return call.getNameAsString().equals(truth ? "isPresent" : "isEmpty")
                    ? call.getScope().map(Nodes::unwrap).orElse(null) : null;
        }
        EmptyPredicates predicate = EmptyPredicates.resolve(call);
        return predicate.objectTest() && truth != predicate.positiveWhenEmpty()
                ? Nodes.unwrap(call.getArgument(0)) : null;
    }

    public boolean proves(Expression check, boolean truth, Expression read) {
        Expression tested = checked(check, truth);
        return tested != null && implies(tested, read, 0);
    }

    public boolean requiredFor(Expression tested, Expression read) {
        return implies(Nodes.unwrap(tested), read, 0);
    }

    private boolean implies(Expression tested, Expression read, int depth) {
        if (depth > LIMIT) {
            return false;
        }
        if (tested instanceof MethodCallExpr step && DERIVED.contains(step.getNameAsString())
                && step.getScope().isPresent()) {
            return implies(Nodes.unwrap(step.getScope().get()), read, depth + 1);
        }
        if (tested.isArrayAccessExpr() || tested.isMethodCallExpr()) {
            return elements.sameRead(tested, read) || tested instanceof MethodCallExpr first
                    && read instanceof MethodCallExpr second && getters.sameRead(first, second, fields);
        }
        if (tested.isFieldAccessExpr() || read.isFieldAccessExpr() || LocalTypes.findDeclaration(tested)
                .flatMap(Node::getParentNode).filter(FieldDeclaration.class::isInstance).isPresent()) {
            return fields.sameRead(tested, read);
        }
        Set<Node> before = definitions(tested);
        Set<Node> after = definitions(read);
        if (tested instanceof NameExpr && read instanceof NameExpr && tested.equals(read)
                && LocalTypes.findDeclaration(tested).filter(node -> LocalTypes.findDeclaration(read).orElse(null) == node
                && (!ConstantValues.isReassigned(node) || !before.isEmpty() && before.size() == after.size()
                && before.stream().allMatch(site -> after.stream().anyMatch(other -> site == other)))).isPresent()) {
            return true;
        }
        Expression source = singleSource(before);
        if (source != null && (source.isNameExpr() || source instanceof MethodCallExpr call
                && DERIVED.contains(call.getNameAsString()))
                && implies(source, read, depth + 1)) {
            return true;
        }
        Expression copy = singleSource(after);
        return copy != null && copy.isNameExpr() && implies(tested, copy, depth + 1);
    }

    public boolean alwaysPresent(Expression expression) {
        return present(expression, 0);
    }

    private boolean present(Expression value, int depth) {
        if (value == null || depth > LIMIT) {
            return false;
        }
        if (value instanceof NameExpr) {
            if (Guards.guardedByBranch(value, (test, truth) -> proves(test, truth, value))) {
                return true;
            }
            Set<Node> sites = definitions(value);
            return !sites.isEmpty() && sites.size() <= LIMIT
                    && sites.stream().allMatch(site -> present(source(site), depth + 1));
        }
        if (value.isConditionalExpr()) {
            return present(Nodes.unwrap(value.asConditionalExpr().getThenExpr()), depth + 1)
                    && present(Nodes.unwrap(value.asConditionalExpr().getElseExpr()), depth + 1);
        }
        if (value instanceof MethodCallExpr terminal
                && (JupiterTestInfo.hasMethod(terminal, callbacks) || StreamPresence.proven(terminal))) {
            return true;
        }
        if (value instanceof MethodCallExpr unwrap && unwrap.getNameAsString().equals("orElseThrow")
                && unwrap.getScope().map(LocalTypes::initialExpression).orElse(null) instanceof MethodCallExpr factory
                && factory.getNameAsString().equals("of") && factory.getArguments().size() == 1
                && LibrarySymbols.on(factory, "java.util.Optional")) {
            return present(Nodes.unwrap(factory.getArgument(0)), depth + 1);
        }
        if (!(value instanceof MethodCallExpr call) || call.getArguments().size() != 1) {
            return false;
        }
        Expression argument = Nodes.unwrap(call.getArgument(0));
        return switch (call.getNameAsString()) {
            case "of" -> LibrarySymbols.on(call, "java.util.Optional")
                    || LibrarySymbols.on(call, "java.util.OptionalInt")
                    || LibrarySymbols.on(call, "java.util.OptionalLong")
                    || LibrarySymbols.on(call, "java.util.OptionalDouble");
            case "ofNullable" -> LibrarySymbols.on(call, "java.util.Optional")
                    && (notNull(argument) || OptionalTransform.guarded(argument));
            case "or" -> call.getScope().filter(receiver -> present(Nodes.unwrap(receiver), depth + 1)).isPresent()
                    || argument instanceof LambdaExpr fallback && fallback.getParameters().isEmpty()
                    && present(OptionalTransform.result(fallback), depth + 1);
            case "map", "filter", "flatMap" -> keepsValue(call, argument)
                    && call.getScope().filter(receiver -> present(Nodes.unwrap(receiver), depth + 1)).isPresent();
            default -> false;
        };
    }

    public static boolean keepsValue(MethodCallExpr call, Expression argument) {
        return call.getNameAsString().equals("map") && argument instanceof MethodCallExpr identity
                && identity.getArguments().isEmpty() && identity.getNameAsString().equals("identity")
                && LibrarySymbols.qualified(identity, "java.util.function.Function")
                || OptionalTransform.preserves(call, argument);
    }

    public static boolean notNull(Expression expression) {
        return expression.isLiteralExpr() && !expression.isNullLiteralExpr()
                || expression.isObjectCreationExpr() || expression.isArrayCreationExpr() || expression.isClassExpr()
                || expression.isThisExpr() || expression instanceof MethodCallExpr call
                && (call.getNameAsString().equals("requireNonNull") && LibrarySymbols.qualified(call, "java.util.Objects")
                || NullInputs.knownMapping(call));
    }

    private Set<Node> definitions(Expression value) {
        if (!(value instanceof NameExpr name)) {
            return Set.of();
        }
        return Nodes.enclosingCallable(name)
                .flatMap(method -> methods.computeIfAbsent(method, ReachingDefinitions::forValueReads).definitionsOf(name))
                .orElse(Set.of());
    }

    private static Expression singleSource(Set<Node> sites) {
        return sites.size() == 1 ? source(sites.iterator().next()) : null;
    }

    private static Expression source(Node site) {
        if (site instanceof VariableDeclarator declarator) {
            return declarator.getInitializer().map(Nodes::unwrap).orElse(null);
        }
        return site instanceof AssignExpr assignment ? Nodes.unwrap(assignment.getValue()) : null;
    }
}
