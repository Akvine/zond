package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.iteration.ListStorage.Layout;

import java.util.Map;
import java.util.Set;

/** Отдельно проверяем смену версии списка и изменение числа элементов. У sort и replaceAll размер сохраняется. */
public record ListMutation(MethodCallExpr site, Expression receiver, ListStorage target, MethodCallExpr operation) {
    public record Argument(Expression receiver, ListStorage storage) {
        public static Argument bind(Expression input, LocalDefinitions definitions, Map<Node, Argument> bindings) {
            ListStorage storage = ListStorage.of(input, definitions);
            Argument parent = bindings.get(storage.root().owner());
            return parent == null ? new Argument(input, storage)
                    : new Argument(parent.receiver(), storage.bind(parent.storage()));
        }
    }

    public boolean changesSize() {
        return structural(operation);
    }
    private static final Set<String> STRUCTURAL = Set.of("add", "addAll", "addFirst", "addLast", "remove",
            "removeFirst", "removeLast", "removeAll", "removeIf", "retainAll", "clear", "push", "pop", "poll",
            "pollFirst", "pollLast", "offer", "offerFirst", "offerLast", "addElement", "insertElementAt",
            "removeElement", "removeElementAt", "removeAllElements", "setSize");
    private static final Set<String> ORDER = Set.of("sort", "replaceAll", "trimToSize", "ensureCapacity");
    private static final Set<String> BULK = Set.of("swap", "fill", "shuffle", "copy", "rotate", "reverse");
    private static final Set<String> STATIC = Set.of("addAll", "sort", "replaceAll", "swap", "fill",
            "shuffle", "copy", "rotate", "reverse");

    public static boolean candidate(MethodCallExpr call) {
        String method = call.getNameAsString();
        return STRUCTURAL.contains(method) || ORDER.contains(method) || BULK.contains(method) || method.equals("set");
    }

    public static boolean structural(MethodCallExpr call) {
        return STRUCTURAL.contains(call.getNameAsString());
    }

    public static boolean iteratorChange(MethodCallExpr call) {
        return structural(call) || ORDER.contains(call.getNameAsString());
    }

    public static boolean utility(MethodCallExpr call) {
        return STATIC.contains(call.getNameAsString()) && !call.getArguments().isEmpty()
                && LibrarySymbols.on(call, "java.util.Collections");
    }

    public static ListMutation find(MethodCallExpr call, LocalDefinitions definitions) {
        return find(call, call, definitions, Map.of());
    }

    public static ListMutation find(MethodCallExpr site, MethodCallExpr call, LocalDefinitions definitions,
                                    Map<Node, Argument> bindings) {
        if (!candidate(call)) {
            return null;
        }
        boolean utility = utility(call);
        Expression receiver = utility ? call.getArgument(0) : call.getScope().orElse(null);
        if (receiver == null) {
            return null;
        }
        Expression current = definitions.source(receiver);
        boolean cursor = current instanceof MethodCallExpr get && Evidence.named(get, "listIterator", "iterator")
                && get.getScope().isPresent();
        if (cursor) {
            receiver = current.asMethodCallExpr().getScope().orElseThrow();
        }
        Argument argument = Argument.bind(receiver, definitions, bindings);
        ListStorage target = argument.storage();
        if (cursor && target.layout() == Layout.COPY_ON_WRITE || !invalidates(call, target, utility)) {
            return null;
        }
        return new ListMutation(site, argument.receiver(), target, call);
    }

    public static boolean invalidates(MethodCallExpr call, ListStorage target, boolean utility) {
        Layout type = target.layout();
        if (target.readOnly() || type == Layout.FIXED) {
            return false;
        }
        String method = call.getNameAsString();
        boolean array = type == Layout.ARRAY || type == Layout.VECTOR;
        boolean copy = type == Layout.COPY_ON_WRITE;
        if (method.equals("sort") || method.equals("replaceAll") && !utility) {
            return copy || array && target.slice() == null;
        }
        if (method.equals("trimToSize") || method.equals("ensureCapacity")) {
            return array && target.slice() == null && ListContents.mayResize(call, target);
        }
        if (method.equals("set")) {
            return copy && !sameElement(call);
        }
        if (utility && (BULK.contains(method) || method.equals("replaceAll"))) {
            return copy && !sameSwap(call);
        }
        if (!structural(call)) {
            return false;
        }
        if (method.equals("addAll")) {
            if (utility) {
                return call.getArguments().size() > 1;
            }
            if (!call.getArguments().isEmpty() && empty(call.getArguments().getLast().orElseThrow())) {
                return array && target.slice() == null;
            }
        }
        if (method.equals("removeIf") && call.getArguments().size() == 1) {
            Expression test = LocalTypes.initialExpression(call.getArgument(0));
            if (test.isLambdaExpr() && test.asLambdaExpr().getExpressionBody()
                    .flatMap(ConstantValues::evaluate).filter(Boolean.FALSE::equals).isPresent()) {
                return false;
            }
        }
        if (method.equals("removeAll") && call.getArguments().size() == 1 && empty(call.getArgument(0))) {
            return false;
        }
        return type == Layout.VECTOR && (method.equals("remove") || method.equals("removeElement"))
                || !ListContents.knownNoChange(call, target);
    }

    public static boolean empty(Expression expression) {
        return IterationBounds.upperBound(expression, 8) == 0;
    }

    public static boolean sameElement(MethodCallExpr call) {
        if (call.getArguments().size() != 2 || call.getScope().isEmpty()
                || !(Nodes.unwrap(call.getArgument(1)) instanceof MethodCallExpr get)
                || !get.getNameAsString().equals("get") || get.getArguments().size() != 1
                || get.getScope().isEmpty()) {
            return false;
        }
        Expression source = LocalTypes.aliasReference(call.getScope().get());
        Expression other = LocalTypes.aliasReference(get.getScope().get());
        return (source.isNameExpr() || source.isFieldAccessExpr()) && source.equals(other)
                && sameIndex(call.getArgument(0), get.getArgument(0));
    }

    public static boolean sameSwap(MethodCallExpr call) {
        return call.getNameAsString().equals("swap") && call.getArguments().size() == 3
                && sameIndex(call.getArgument(1), call.getArgument(2));
    }

    public static boolean sameIndex(Expression first, Expression second) {
        long left = IterationBounds.nonNegative(first);
        return left >= 0 && left == IterationBounds.nonNegative(second)
                || first.isNameExpr() && first.equals(second);
    }
}
