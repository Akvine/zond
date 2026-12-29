package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Записи в элементы по локальным ссылкам. Изменения в неизвестном коде сбрасывают доказательство. */
public final class ElementHistory {
    private static final Set<String> READS = Set.of("get", "getFirst", "getLast", "getOrDefault", "isEmpty",
            "size", "contains", "containsKey", "containsValue", "indexOf", "lastIndexOf", "stream", "parallelStream");
    private static final Set<String> VIEWS = Set.of("subList", "reversed", "listIterator", "iterator", "values",
            "keySet", "entrySet", "descendingMap", "subMap", "headMap", "tailMap");
    private final Map<Node, List<Expression>> actions = new IdentityHashMap<>();

    public record Access(Expression collection, Expression key) {
        public static Access of(Expression value) {
            if (value instanceof ArrayAccessExpr cell) {
                return new Access(cell.getName(), cell.getIndex());
            }
            if (value instanceof MethodCallExpr call && call.getScope().isPresent()
                    && call.getNameAsString().equals("get") && call.getArguments().size() == 1) {
                return new Access(call.getScope().get(), call.getArgument(0));
            }
            if (value instanceof MethodCallExpr call && call.getNameAsString().equals("get")
                    && call.getArguments().isEmpty() && call.getScope().isPresent()
                    && LibraryTypes.isType(call.getScope().get(), "java.util.concurrent.atomic.AtomicReference")) {
                return new Access(call.getScope().get(), null);
            }
            return null;
        }
    }

    public boolean sameRead(Expression tested, Expression read) {
        Access before = Access.of(tested);
        Access after = Access.of(read);
        return before != null && after != null && before.key() != null && after.key() != null && sameKey(before.key(), after.key())
                && unchanged(before.collection(), after.collection(), after.key(), tested, read);
    }

    public boolean unchanged(Expression source, Expression receiver, Expression key, Node proof, Node use) {
        Node root = stableRoot(receiver);
        if (root == null || root != stableRoot(source) || !Evidence.before(proof, use) || backing(receiver) != null) {
            return false;
        }
        Node owner = Nodes.enclosingCallable(use).orElse(null);
        if (owner == null || !Nodes.isInside(proof, owner) || Nodes.isInNestedScope(use, owner)) {
            return false;
        }
        for (Expression action : events(owner)) {
            if (Evidence.between(proof, action, use) && invalidates(action, root, key)
                    && !ConstantValues.isUnreachable(action, owner)) {
                return false;
            }
        }
        return true;
    }

    public List<Expression> events(Node owner) {
        return actions.computeIfAbsent(owner, ElementHistory::index);
    }

    public static Node stableRoot(Expression value) {
        Node declaration = LocalTypes.aliasRoot(value).orElse(null);
        if (declaration == null || ConstantValues.isReassigned(declaration)
                || declaration.getParentNode().orElse(null) instanceof FieldDeclaration field && !field.isFinal()) {
            return null;
        }
        return declaration;
    }

    public static boolean sameKey(Expression left, Expression right) {
        Expression a = Nodes.unwrap(left);
        Expression b = Nodes.unwrap(right);
        if (a instanceof NameExpr first && b instanceof NameExpr second) {
            return AssertedValues.sameValue(first, second)
                    || stableRoot(first) != null && stableRoot(first) == stableRoot(second);
        }
        return a.isLiteralExpr() && a.equals(b);
    }

    public static List<Expression> index(Node owner) {
        List<Expression> result = new ArrayList<>();
        owner.walk(Expression.class, expression -> {
            if (expression.getEnd().isPresent() && (expression.isAssignExpr() || expression.isObjectCreationExpr()
                    || expression.isMethodCallExpr())) {
                result.add(expression);
            }
        });
        result.sort(Comparator.comparing(expression -> expression.getEnd().orElseThrow()));
        return result;
    }

    public static boolean invalidates(Expression action, Node root, Expression key) {
        if (action instanceof AssignExpr assignment) {
            Expression target = Nodes.unwrap(assignment.getTarget());
            return target instanceof ArrayAccessExpr cell && aliases(cell.getName(), root)
                    || aliases(assignment.getValue(), root);
        }
        if (action instanceof ObjectCreationExpr creation) {
            return passed(creation.getArguments(), root);
        }
        MethodCallExpr call = action.asMethodCallExpr();
        List<Expression> inputs = call.getArguments();
        Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
        if (receiver != null && aliases(receiver, root)) {
            if (call.getNameAsString().equals("put") && inputs.size() == 2 && key != null && key.isStringLiteralExpr()
                    && inputs.getFirst().isStringLiteralExpr()) {
                return key.asStringLiteralExpr().asString().equals(inputs.getFirst().asStringLiteralExpr().asString());
            }
            return !READS.contains(call.getNameAsString());
        }
        if (receiver != null && (viewOf(receiver, root) || captures(receiver, root))) {
            return true;
        }
        return passed(inputs, root);
    }

    public static boolean captures(Expression input, Node root) {
        Expression source = LocalTypes.initialExpression(input);
        if (source.isMethodReferenceExpr()) {
            return aliases(source.asMethodReferenceExpr().getScope(), root);
        }
        return source.isLambdaExpr() && source.findFirst(NameExpr.class, name -> aliases(name, root)).isPresent();
    }

    public static boolean passed(List<Expression> inputs, Node root) {
        for (Expression input : inputs) {
            if (aliases(input, root) || viewOf(input, root) || captures(input, root)) {
                return true;
            }
        }
        return false;
    }

    public static boolean viewOf(Expression value, Node root) {
        Expression parent = backing(value);
        for (int i = 0; i < 8 && parent != null; i++) {
            if (aliases(parent, root)) {
                return true;
            }
            parent = backing(parent);
        }
        return parent != null;
    }

    public static Expression backing(Expression value) {
        if (!(LocalTypes.initialExpression(value) instanceof MethodCallExpr call)) {
            return null;
        }
        if (call.getArguments().size() == 1 && call.getNameAsString().equals("asList")
                && LibrarySymbols.on(call, "java.util.Arrays") && FactoryInputs.referenceArray(call.getArgument(0))) {
            return call.getArgument(0);
        }
        return VIEWS.contains(call.getNameAsString()) ? call.getScope().orElse(null) : null;
    }

    public static Node root(Expression value) {
        Expression current = Nodes.unwrap(value);
        for (int i = 0; i < 8; i++) {
            if (current.isTypeExpr()) {
                return LocalTypes.findDeclaration(current, current.asTypeExpr().getType().asString()).orElse(null);
            }
            if (current.isCastExpr() && current.asCastExpr().getType().isReferenceType()) {
                current = Nodes.unwrap(current.asCastExpr().getExpression());
                continue;
            }
            Expression alias = LocalTypes.aliasReference(current);
            Expression initial = LocalTypes.findInitializer(alias).map(Nodes::unwrap).orElse(null);
            if (initial == null || !initial.isCastExpr() || LocalTypes.stableLocal(alias).isEmpty()) {
                return LocalTypes.findDeclaration(alias).orElse(null);
            }
            current = initial;
        }
        return null;
    }

    public static boolean aliases(Expression value, Node root) {
        return root(value) == root;
    }
}
