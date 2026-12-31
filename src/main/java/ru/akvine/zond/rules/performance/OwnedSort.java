package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.rules.streams.OrderCallbacks;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Внешний владелец видит перестановку даже при единственном get(0) в текущем методе. */
public record OwnedSort(InPlaceSort sort, VariableDeclarator local, Node owner) {
    private static final Set<String> LIST_CONSTRUCTORS = Set.of("ArrayList", "LinkedList", "Vector",
            "CopyOnWriteArrayList", "Stack");

    public static OwnedSort find(InPlaceSort sort, OrderCallbacks callbacks, MembershipBounds bounds) {
        if (!sort.input().isNameExpr() || !(sort.site().getParentNode().orElse(null) instanceof ExpressionStmt)) {
            return null;
        }
        VariableDeclarator local = LocalTypes.stableLocal(LocalTypes.aliasReference(sort.input())).orElse(null);
        if (local == null || local.getInitializer().isEmpty() || GuardedSize.small(local, sort.site())) {
            return null;
        }
        Node scope = Nodes.localBindingScope(local).orElse(null);
        Expression initial = Nodes.unwrap(local.getInitializer().get());
        if (scope == null || Nodes.isInNestedScope(sort.site(), scope)
                || Loops.enclosingIteration(sort.site()).filter(loop -> !Nodes.isInside(local, loop)).isPresent()
                || !owned(initial, sort.array()) || IterationBounds.isSmallSource(initial)
                || !sort.array() && bounds.smallCopy(local, initial, sort.site())
                || sort.comparator() != null && !callbacks.safe(sort.comparator())) {
            return null;
        }
        return new OwnedSort(sort, local, scope);
    }

    public static boolean owned(Expression initial, boolean array) {
        if (array) {
            return freshArray(initial);
        }
        if (initial instanceof MethodCallExpr wrapper && wrapper(wrapper)) {
            ObjectCreationExpr copy = MembershipSources.wrappedCreation(wrapper);
            return copy != null && LinearSources.listType(copy.getType());
        }
        if (initial instanceof ObjectCreationExpr copy) {
            return copy.getAnonymousClassBody().isEmpty() && LinearSources.listType(copy.getType());
        }
        if (!(initial instanceof MethodCallExpr call) || call.getArguments().size() != 1) {
            return false;
        }
        Expression source = Nodes.unwrap(call.getArgument(0));
        if (call.getNameAsString().equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")) {
            return freshArray(source);
        }
        if (!call.getNameAsString().equals("collect") || !(source instanceof MethodCallExpr collector)
                || !LibrarySymbols.on(collector, "java.util.stream.Collectors")) {
            return false;
        }
        if (collector.getNameAsString().equals("toList")) {
            return true;
        }
        if (!collector.getNameAsString().equals("toCollection") || collector.getArguments().size() != 1) {
            return false;
        }
        Expression factory = LocalTypes.initialExpression(collector.getArgument(0));
        return factory instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("new")
                && LIST_CONSTRUCTORS.contains(Nodes.receiverLabel(reference.getScope()))
                || factory.isLambdaExpr() && factory.asLambdaExpr().getExpressionBody()
                .filter(Expression::isObjectCreationExpr).map(Expression::asObjectCreationExpr)
                .filter(copy -> LinearSources.listType(copy.getType()) && copy.getAnonymousClassBody().isEmpty()).isPresent();
    }

    public static boolean wrapper(MethodCallExpr call) {
        return !call.getArguments().isEmpty() && Evidence.named(call, "checkedList", "synchronizedList")
                && LibrarySymbols.on(call, "java.util.Collections");
    }

    public static boolean freshArray(Expression initial) {
        if (initial.isArrayCreationExpr() || initial.isArrayInitializerExpr()) {
            return true;
        }
        if (!(initial instanceof MethodCallExpr call)) {
            return false;
        }
        if (Evidence.named(call, "copyOf", "copyOfRange") && LibrarySymbols.on(call, "java.util.Arrays")) {
            return true;
        }
        if (call.getScope().isEmpty()) {
            return false;
        }
        Expression receiver = call.getScope().get();
        if (call.getNameAsString().equals("clone") && call.getArguments().isEmpty()) {
            return LocalTypes.typeOf(receiver).orElse("").endsWith("[]") || receiver.isArrayCreationExpr();
        }
        if (!call.getNameAsString().equals("toArray")
                || !LinearSources.isCollection(receiver) && !IterationBounds.isStream(receiver)) {
            return false;
        }
        if (call.getArguments().size() == 1) {
            Expression buffer = Nodes.unwrap(call.getArgument(0));
            return buffer.isArrayCreationExpr() || buffer instanceof MethodReferenceExpr factory
                    && factory.getIdentifier().equals("new") && factory.getScope().isTypeExpr()
                    && factory.getScope().asTypeExpr().getType().isArrayType();
        }
        return call.getArguments().isEmpty();
    }
}
