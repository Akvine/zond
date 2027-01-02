package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConcreteReceiver;
import ru.akvine.zond.rules.support.ElementHistory;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamContract;
import ru.akvine.zond.rules.support.iteration.ListMutation;
import ru.akvine.zond.rules.support.iteration.ListStorage;

import java.util.Optional;
import java.util.Set;

/** У поля важен конкретный объект. Представление списка может изменить размер исходной коллекции. */
public record ListIdentity(Node root, Node holder, Node backing, boolean fixed) {
    private static final Set<String> ADDITIONS = Set.of(
            "add", "addAll", "addFirst", "addLast", "offer", "offerFirst", "offerLast", "push");
    private static final Set<String> QUERIES = Set.of(
            "binarySearch", "disjoint", "frequency", "indexOfSubList", "lastIndexOfSubList", "min", "max");

    public static ListIdentity of(Expression collection) {
        Expression key = LocalTypes.aliasReference(collection);
        if (key instanceof FieldAccessExpr field && !field.getScope().isThisExpr()) {
            Node receiver = LocalTypes.aliasRoot(field.getScope()).orElse(null);
            return receiver == null ? null : new ListIdentity(field, receiver, null, false);
        }
        Node declared = ElementHistory.root(key);
        if (declared == null) {
            declared = LocalTypes.findDeclaration(key).orElse(null);
        }
        if (declared == null) {
            return null;
        }
        Expression base = ListStorage.iterationSource(key);
        Node storage = base == key ? null : ElementHistory.root(base);
        return new ListIdentity(declared, null, storage, fixedSize(LocalTypes.initialExpression(base)));
    }

    public static Optional<String> memberType(FieldAccessExpr field) {
        return ConcreteReceiver.field(field).map(variable -> LocalTypes.typeName(variable.getType()));
    }

    public static boolean fixedSize(Expression value) {
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        if (Evidence.named(call, "copyOf", "of") && LibrarySymbols.on(call, "java.util.List")
                || call.getNameAsString().equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")) {
            return true;
        }
        if (call.getNameAsString().equals("collect") && call.getArguments().size() == 1
                && Nodes.unwrap(call.getArgument(0)) instanceof MethodCallExpr collector
                && collector.getNameAsString().equals("toUnmodifiableList")
                && LibrarySymbols.qualified(collector, "java.util.stream.Collectors")) {
            return StreamContract.onStream(call);
        }
        return call.getNameAsString().equals("toList") && call.getArguments().isEmpty()
                && StreamContract.onStream(call);
    }

    public boolean same(Expression source) {
        if (source == null) {
            return false;
        }
        if (root instanceof FieldAccessExpr field) {
            return LocalTypes.initialExpression(source) instanceof FieldAccessExpr other
                    && field.getNameAsString().equals(other.getNameAsString()) && owner(other.getScope());
        }
        return LocalTypes.aliasRoot(source).orElse(null) == root || ElementHistory.aliases(source, root);
    }

    public boolean owner(Expression value) {
        return holder != null && LocalTypes.aliasRoot(value).orElse(null) == holder;
    }

    public boolean replaces(Expression target) {
        return same(target) || owner(target);
    }

    public boolean related(Expression input) {
        if (same(input)) {
            return true;
        }
        Expression base = ListStorage.iterationSource(input);
        return base != input && same(base) || ElementHistory.viewOf(input, root)
                || backing != null && (ElementHistory.aliases(base, backing) || ElementHistory.viewOf(base, backing));
    }

    public boolean canEmpty(MethodCallExpr call) {
        if (fixed) {
            return false;
        }
        if (holder != null && call.getScope().filter(this::owner).isPresent()) {
            return true;
        }
        if (ListMutation.structural(call) && !ADDITIONS.contains(call.getNameAsString())
                && call.getScope().filter(this::related).isPresent()) {
            return true;
        }
        for (Expression argument : call.getArguments()) {
            if (owner(argument) || related(argument)) {
                return !preservesSize(call);
            }
        }
        return false;
    }

    public static boolean preservesSize(MethodCallExpr call) {
        String name = call.getNameAsString();
        return ListMutation.utility(call)
                || name.equals("copyOf") && LibrarySymbols.on(call, "java.util.List")
                || QUERIES.contains(name) && LibrarySymbols.on(call, "java.util.Collections")
                || name.equals("requireNonNull") && LibrarySymbols.on(call, "java.util.Objects")
                || name.equals("format") && LibrarySymbols.on(call, "java.lang.String")
                || name.equals("formatted") && call.getScope().filter(value ->
                value.isStringLiteralExpr() || value.isTextBlockLiteralExpr() || LibraryTypes.isType(value, "java.lang.String"))
                .isPresent();
    }
}
