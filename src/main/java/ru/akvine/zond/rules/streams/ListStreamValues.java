package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantEvaluator;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.FactoryInputs;
import ru.akvine.zond.rules.support.KeyConstants;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalArraySnapshot;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Представление Arrays.asList и изменяемые копии. List.copyOf фиксирует значения в момент вызова. */
public final class ListStreamValues {
    private static final int MAX_STATEMENTS = 128;
    private static final int MAX_EDITS = 128;

    private final Set<Node> aliases = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> names = new HashSet<>();
    private final List<Object> values;
    private final boolean ordered;
    private final boolean resizable;
    private int edits;

    public ListStreamValues(StreamValues initial, boolean resizable) {
        values = new ArrayList<>(initial.values());
        ordered = initial.ordered();
        this.resizable = resizable;
    }

    public static StreamValues read(Expression use, Expression terminal, int depth) {
        if (depth >= 12) {
            return null;
        }
        Expression current = LocalTypes.initialExpression(use);
        if (current instanceof ObjectCreationExpr created && created.getArguments().size() == 1
                && created.getAnonymousClassBody().isEmpty() && LibraryTypes.isType(created.getType(), "java.util.ArrayList")) {
            StreamValues original = read(created.getArgument(0), created, depth + 1);
            return original == null ? null : updated(original, current, use, terminal, true, null);
        }
        if (!(current instanceof MethodCallExpr call)) {
            return null;
        }
        String method = call.getNameAsString();
        if (method.equals("copyOf") && call.getArguments().size() == 1 && LibrarySymbols.on(call, "java.util.List")) {
            return read(call.getArgument(0), call, depth + 1);
        }
        if (method.equals("of") && LibrarySymbols.on(call, "java.util.List")) {
            return StreamValues.of(FactoryInputs.arguments(call), "");
        }
        if (method.equals("of") && LibrarySymbols.on(call, "java.util.Set")) {
            StreamValues set = StreamValues.of(FactoryInputs.arguments(call), "");
            return set == null || set.equality() != StreamValues.Equality.DISTINCT ? null : set.unordered();
        }
        if (method.equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")) {
            FactoryInputs inputs = FactoryInputs.arguments(call, terminal);
            StreamValues original = StreamValues.of(inputs, "");
            return original == null ? null : updated(original, call, use, terminal, false, inputs);
        }
        return null;
    }

    public static StreamValues updated(StreamValues original, Expression factory, Expression use,
                                       Expression terminal, boolean resizable, FactoryInputs inputs) {
        if (LocalTypes.isolatedInitializer(factory, use, terminal)) {
            return original;
        }
        VariableDeclarator root = factory.findAncestor(VariableDeclarator.class).orElse(null);
        if (root == null || root.getInitializer().map(Nodes::unwrap).orElse(null) != factory
                || ConstantValues.isReassigned(root)) {
            return null;
        }
        ExpressionStmt declaration = root.findAncestor(ExpressionStmt.class).orElse(null);
        if (declaration == null || !(declaration.getParentNode().orElse(null) instanceof BlockStmt block)
                || !Nodes.isInside(terminal, block) || Nodes.isInNestedScope(terminal, block)) {
            return null;
        }
        ListStreamValues snapshot = new ListStreamValues(original, resizable);
        snapshot.bind(root);
        if (!snapshot.replay(block, declaration, Nodes.unwrap(use), terminal)) {
            return null;
        }
        // При одновременных изменениях через массив и список порядок не определяем по одному представлению.
        if (snapshot.edits != 0 && inputs != null && inputs.spread() && factory instanceof MethodCallExpr call
                && !sameContents(inputs, FactoryInputs.arguments(call))) {
            return null;
        }
        return new StreamValues(snapshot.values, original.complete(), original.ordered());
    }

    public static boolean sameContents(FactoryInputs current, FactoryInputs initial) {
        if (!initial.spread() || current.values().size() != initial.values().size()) {
            return false;
        }
        for (int i = 0; i < current.values().size(); i++) {
            if (current.values().get(i) != initial.values().get(i)) {
                return false;
            }
        }
        return true;
    }

    public void bind(VariableDeclarator local) {
        aliases.add(local);
        names.add(local.getNameAsString());
    }

    public boolean alias(NameExpr name) {
        return names.contains(name.getNameAsString()) && aliases.contains(LocalTypes.findDeclaration(name).orElse(null));
    }

    public boolean replay(BlockStmt block, Statement declaration, Expression use, Expression terminal) {
        int start = block.getStatements().indexOf(declaration);
        for (int i = start; i >= 0 && i < block.getStatements().size() && i - start <= MAX_STATEMENTS; i++) {
            Statement statement = block.getStatement(i);
            boolean consumer = Nodes.isInside(terminal, statement);
            for (NameExpr name : statement.findAll(NameExpr.class)) {
                if (name == use || !alias(name) || ConstantValues.isUnreachable(name, block)) {
                    continue;
                }
                Node parent = ValueOrigins.parent(name);
                if (consumer || Nodes.isInNestedScope(name, block)) {
                    return false;
                }
                if (parent instanceof VariableDeclarator local && !ConstantValues.isReassigned(local)) {
                    bind(local);
                } else if (!(parent instanceof MethodCallExpr call)
                        || call.getScope().map(Nodes::unwrap).orElse(null) != name || ++edits > MAX_EDITS
                        || !LocalArraySnapshot.executesOnce(call, block) || !apply(call)) {
                    return false;
                }
            }
            if (consumer) {
                return use instanceof NameExpr name && alias(name);
            }
        }
        return false;
    }

    public boolean apply(MethodCallExpr call) {
        String method = call.getNameAsString();
        if (method.equals("replaceAll") && call.getArguments().size() == 1) {
            return replace(Nodes.unwrap(call.getArgument(0)));
        }
        if (method.equals("set") && ordered && call.getArguments().size() == 2) {
            Long index = ConstantOperations.number(call.getArgument(0));
            Object key = KeyConstants.value(call.getArgument(1));
            if (index != null && index >= 0 && index < values.size() && known(key)) {
                values.set(index.intValue(), key);
                return true;
            }
        }
        if (resizable && method.equals("add") && call.getArguments().size() == 1 && values.size() < FactoryInputs.LIMIT) {
            Object key = KeyConstants.value(call.getArgument(0));
            return known(key) && values.add(key);
        }
        return false;
    }

    public static boolean known(Object key) {
        return key != null && !(key instanceof KeyConstants.Reference);
    }

    public boolean replace(Expression function) {
        if (!(function instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1
                || lambda.getExpressionBody().isEmpty() || values.size() > 64) {
            return false;
        }
        Expression body = lambda.getExpressionBody().orElseThrow();
        for (int i = 0; i < values.size(); i++) {
            ConstantEvaluator evaluator = ConstantEvaluator.bound(lambda.getParameter(0), values.get(i));
            Object replacement = evaluator.value(body).orElse(null);
            if (!known(replacement)) {
                return false;
            }
            values.set(i, replacement);
        }
        return true;
    }
}
