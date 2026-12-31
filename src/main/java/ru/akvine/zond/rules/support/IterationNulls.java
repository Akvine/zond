package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;

import java.util.Optional;
import java.util.Set;

/** Условный выход становится безусловным только при известном составе источника for-each. */
public final class IterationNulls {
    private static final Set<String> EMPTY_CONSTRUCTORS = Set.of("ArrayList", "LinkedList", "HashSet",
            "LinkedHashSet", "Vector", "CopyOnWriteArrayList", "CopyOnWriteArraySet", "ArrayDeque");
    private static final Set<String> OBSERVERS = Set.of("size", "isEmpty", "contains", "get", "getFirst",
            "getLast", "containsAll", "indexOf", "lastIndexOf", "clear");

    private IterationNulls() {
    }

    public static Optional<Boolean> condition(Expression expression) {
        Expression condition = Nodes.unwrap(expression);
        Expression tested;
        boolean positive;
        if (condition instanceof BinaryExpr relation && (relation.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                || relation.getOperator() == BinaryExpr.Operator.EQUALS)) {
            if (Nodes.unwrap(relation.getLeft()).isNullLiteralExpr()) {
                tested = relation.getRight();
            } else if (Nodes.unwrap(relation.getRight()).isNullLiteralExpr()) {
                tested = relation.getLeft();
            } else {
                return Optional.empty();
            }
            positive = relation.getOperator() == BinaryExpr.Operator.NOT_EQUALS;
        } else if (condition instanceof MethodCallExpr call && call.getArguments().size() == 1
                && Evidence.named(call, "nonNull", "isNull") && LibrarySymbols.on(call, "java.util.Objects")) {
            tested = call.getArgument(0);
            positive = call.getNameAsString().equals("nonNull");
        } else {
            return Optional.empty();
        }
        ForEachStmt loop = tested.findAncestor(ForEachStmt.class).orElse(null);
        if (loop == null || !Nodes.unwrap(tested).isNameExpr()) {
            return Optional.empty();
        }
        VariableDeclarator element = loop.getVariable().getVariable(0);
        if (LocalTypes.findDeclaration(Nodes.unwrap(tested)).orElse(null) != element || ConstantValues.isReassigned(element)) {
            return Optional.empty();
        }
        return element.getType().isPrimitiveType() || excludesNull(loop.getIterable())
                ? Optional.of(positive) : Optional.empty();
    }

    public static boolean excludesNull(Expression input) {
        Expression source = LocalTypes.initialExpression(input);
        if (source instanceof MethodCallExpr call) {
            return Evidence.named(call, "of", "copyOf") && (LibrarySymbols.on(call, "java.util.List")
                    || LibrarySymbols.on(call, "java.util.Set"));
        }
        if (!(source instanceof ObjectCreationExpr created) || created.getAnonymousClassBody().isPresent()
                || !created.getArguments().isEmpty() || !LinearSources.libraryType(created.getType(), EMPTY_CONSTRUCTORS)) {
            return false;
        }
        VariableDeclarator local = LocalTypes.stableLocal(input).orElse(null);
        if (local == null || local.getInitializer().map(Nodes::unwrap).orElse(null) != source) {
            return false;
        }
        Node scope = Nodes.localBindingScope(local).orElse(null);
        return scope != null && scope.findFirst(NameExpr.class, use -> use != Nodes.unwrap(input)
                && use.getNameAsString().equals(local.getNameAsString())
                && LocalTypes.findDeclaration(use).orElse(null) == local && !preserves(use)).isEmpty();
    }

    /** Передача списка в неизвестный код, выдача изменяемого вида или алиаса отменяет вывод. */
    public static boolean preserves(NameExpr use) {
        if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call) || call.getScope().orElse(null) != use) {
            return false;
        }
        if (OBSERVERS.contains(call.getNameAsString())) {
            return true;
        }
        int count = call.getArguments().size();
        return (count == 1 && Evidence.named(call, "add", "addFirst", "addLast", "offer", "push")
                || count == 2 && Evidence.named(call, "add", "set"))
                && IterationUse.nonNull(call.getArgument(count - 1));
    }
}
