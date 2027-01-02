package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.flow.ArrayContents;

import java.util.List;
import java.util.Set;

/** Доказательства непустоты действуют только до возможного изменения списка. */
public final class NonEmptyLists {
    private static final Set<String> READS = Set.of("get", "getFirst", "getLast", "size", "isEmpty", "contains");
    private static final Set<String> PRESERVING = Set.of("map", "sorted", "sequential", "parallel", "unordered");

    private NonEmptyLists() {
    }

    public static boolean nonEmptyFactory(Expression source) {
        Expression value = Nodes.unwrap(source);
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            Node declaration = LocalTypes.findDeclaration(value).orElse(null);
            if (!(declaration instanceof VariableDeclarator variable) || ConstantValues.isReassigned(variable)
                    || variable.getParentNode().filter(parent -> parent instanceof FieldDeclaration field
                            && !field.isFinal()).isPresent()) {
                return false;
            }
            value = variable.getInitializer().map(Nodes::unwrap).orElse(null);
        }
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        return switch (call.getNameAsString()) {
            case "singletonList", "singleton" -> call.getArguments().size() == 1
                    && LibrarySymbols.qualified(call, "java.util.Collections");
            case "nCopies" -> call.getArguments().size() == 2 && LibrarySymbols.qualified(call, "java.util.Collections")
                    && ConstantValues.evaluate(call.getArgument(0)).filter(count -> count instanceof Number number
                    && number.intValue() > 0).isPresent();
            default -> false;
        };
    }

    public static boolean fixedSizeArguments(MethodCallExpr factory) {
        if (factory.getArguments().size() != 1) {
            return !factory.getArguments().isEmpty();
        }
        Expression item = Nodes.unwrap(factory.getArgument(0));
        Expression argument = LocalTypes.initialExpression(item);
        String declared = FactoryInputs.declaredType(item);
        if (declared.endsWith("[]") && !ArrayContents.spreads(factory, declared)) {
            return true;
        }
        if (argument.isArrayInitializerExpr()) {
            return !argument.asArrayInitializerExpr().getValues().isEmpty();
        }
        if (argument.isArrayCreationExpr()) {
            if (argument.asArrayCreationExpr().getInitializer().isPresent()) {
                return !argument.asArrayCreationExpr().getInitializer().get().getValues().isEmpty();
            }
            return argument.asArrayCreationExpr().getLevels().get(0).getDimension()
                    .flatMap(ConstantValues::evaluate)
                    .filter(n -> n instanceof Number number && number.intValue() > 0).isPresent();
        }
        if (declared.isEmpty() && argument instanceof MethodCallExpr call) {
            MethodDeclaration method = CallFrame.declared(call);
            if (method == null) {
                return false;
            }
            declared = method.getTypeAsString();
        }
        return !ArrayContents.spreads(factory, declared);
    }

    private static boolean fixedInput(Expression initializer) {
        Expression value = Nodes.unwrap(initializer);
        if (value instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1
                && copy.getAnonymousClassBody().isEmpty()
                && Set.of("ArrayList", "LinkedList", "Vector").contains(copy.getType().getNameAsString())
                && LibraryTypes.isType(copy.getType(), "java.util." + copy.getType().getNameAsString())) {
            value = Nodes.unwrap(copy.getArgument(0));
        } else if (value instanceof MethodCallExpr wrapper && wrapper.getArguments().size() == 1
                && wrapper.getNameAsString().equals("unmodifiableList")
                && LibrarySymbols.qualified(wrapper, "java.util.Collections")) {
            value = Nodes.unwrap(wrapper.getArgument(0));
        }
        if (nonEmptyFactory(value)) {
            return true;
        }
        if (!(LocalTypes.initialExpression(value) instanceof MethodCallExpr factory)) {
            return false;
        }
        return (factory.getNameAsString().equals("asList") && LibrarySymbols.qualified(factory, "java.util.Arrays")
                || factory.getNameAsString().equals("of") && LibrarySymbols.qualified(factory, "java.util.List"))
                && fixedSizeArguments(factory);
    }

    public static boolean proven(Expression list, MethodCallExpr use) {
        if (nonEmptyFactory(list)) {
            return true;
        }
        if (!(list instanceof NameExpr name)) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(name).orElse(null);
        if (!(declared instanceof VariableDeclarator) && !(declared instanceof Parameter)) {
            return false;
        }
        for (Node node = use; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr || node instanceof CallableDeclaration<?>) {
                return false;
            }
            if (node instanceof ForEachStmt loop && Nodes.unwrap(loop.getIterable()).equals(list)
                    && readOnly(loop.getBody(), name)) {
                return true;
            }
            if (node.getParentNode().orElse(null) instanceof BlockStmt block) {
                int position = 0;
                while (position < block.getStatements().size() && block.getStatement(position) != node) {
                    position++;
                }
                for (int i = position - 1; i >= 0; i--) {
                    Statement earlier = block.getStatement(i);
                    if (earlier.isAncestorOf(declared) && declared instanceof VariableDeclarator variable) {
                        return variable.getInitializer().filter(initial -> fixedInput(initial)
                                || initial instanceof MethodCallExpr call && fromGuardedSource(call)).isPresent();
                    }
                    if (!readOnly(earlier, name)) {
                        return false;
                    }
                    if (earlier.isExpressionStmt() && earlier.findFirst(MethodCallExpr.class, call ->
                            call.getScope().filter(name::equals).isPresent() && call.getNameAsString().equals("get")
                                    && mandatory(call, earlier)).isPresent()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean readOnly(Node code, NameExpr list) {
        Node origin = ElementHistory.root(list);
        return origin != null && readOnly(code, origin);
    }

    public static boolean readOnly(Node code, Node origin) {
        for (NameExpr use : code.findAll(NameExpr.class,
                value -> ElementHistory.aliases(value, origin) || ElementHistory.viewOf(value, origin))) {
            if (use.getParentNode().orElse(null) instanceof VariableDeclarator alias
                    && alias.getInitializer().orElse(null) == use && !ConstantValues.isReassigned(alias)) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != use || !READS.contains(call.getNameAsString())) {
                return false;
            }
        }
        return true;
    }

    private static boolean mandatory(MethodCallExpr read, Statement statement) {
        for (Node current = read; current != null && current != statement; current = current.getParentNode().orElse(null)) {
            if (current instanceof LambdaExpr || current instanceof ConditionalExpr || current instanceof SwitchExpr
                    || current instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isPresent()
                    || current instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.AND
                    || binary.getOperator() == BinaryExpr.Operator.OR)) {
                return false;
            }
        }
        return true;
    }

    private static boolean fromGuardedSource(MethodCallExpr factory) {
        if (factory.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
            return false;
        }
        MethodDeclaration method = factory.findAncestor(TypeDeclaration.class)
                .flatMap(owner -> MethodCalls.findCallee(factory, owner)).orElse(null);
        if (method == null || !(method.isPrivate() || method.isStatic() || method.isFinal())) {
            return false;
        }
        List<ReturnStmt> returns = method.findAll(ReturnStmt.class);
        if (returns.size() != 1 || returns.getFirst().getExpression().isEmpty()) {
            return false;
        }
        Expression source = streamInput(returns.getFirst().getExpression().get());
        if (!(source instanceof NameExpr input) || method.findAll(NameExpr.class, input::equals).size() != 1) {
            return false;
        }
        int index = method.getParameters().indexOf(LocalTypes.findDeclaration(input).orElse(null));
        if (index < 0 || index >= factory.getArguments().size()) {
            return false;
        }
        Expression argument = Nodes.unwrap(factory.getArgument(index));
        if (!argument.isNameExpr() && !(argument instanceof MethodCallExpr getter
                && getter.getArguments().isEmpty() && getter.getNameAsString().startsWith("get"))) {
            return false;
        }
        return Guards.isProven(factory, (condition, truth) -> condition instanceof MethodCallExpr check
                && check.getNameAsString().equals(truth ? "isNotEmpty" : "isEmpty")
                && (check.getArguments().isEmpty() && check.getScope().filter(argument::equals).isPresent()
                || check.getArguments().size() == 1 && check.getArgument(0).equals(argument))
                && adjacent(check, factory), ignored -> false);
    }

    private static boolean adjacent(Node check, Node use) {
        Statement guard = check.findAncestor(Statement.class).orElse(null);
        if (guard == null || !(guard.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        int index = block.getStatements().indexOf(guard);
        return index >= 0 && index + 1 < block.getStatements().size() && block.getStatement(index + 1).isAncestorOf(use);
    }

    private static Expression streamInput(Expression value) {
        if (!(value instanceof MethodCallExpr end) || !end.getNameAsString().equals("toList")) {
            return null;
        }
        Expression cursor = end.getScope().orElse(null);
        while (cursor instanceof MethodCallExpr step && PRESERVING.contains(step.getNameAsString())) {
            cursor = step.getScope().orElse(null);
        }
        if (cursor instanceof MethodCallExpr stream && stream.getNameAsString().equals("stream")) {
            return stream.getScope().orElse(null);
        }
        return null;
    }
}
