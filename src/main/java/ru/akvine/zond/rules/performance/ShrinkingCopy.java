package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;

import java.util.Set;

/** Укорочение с полной копией остатка. Срез фиксированной длины и деление пополам имеют другую стоимость. */
public record ShrinkingCopy(CopyBindings bindings, Kind kind) {
    private static final Set<String> LISTS = Set.of("ArrayList", "LinkedList", "Vector");

    public enum Kind {
        STRING, ARRAY, LIST
    }

    public enum Removal {
        UNKNOWN, ZERO, FIXED, DELIMITER
    }

    public static Kind kind(AssignExpr assignment) {
        Type declared = LibraryTypes.declared(assignment.getTarget()).orElse(null);
        if (declared == null) {
            return null;
        }
        if (declared.isArrayType()) {
            return Kind.ARRAY;
        }
        if (LibraryTypes.isType(declared, "java.lang.String")) {
            return Kind.STRING;
        }
        return LinearSources.listType(declared) ? Kind.LIST : null;
    }

    public Removal classify(Expression value) {
        Expression result = bindings.resolve(value);
        if (kind == Kind.LIST && result instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1
                && copy.getAnonymousClassBody().isEmpty() && LinearSources.libraryType(copy.getType(), LISTS)) {
            return subList(copy.getArgument(0));
        }
        if (!(result instanceof MethodCallExpr call)) {
            return Removal.UNKNOWN;
        }
        String method = call.getNameAsString();
        int count = call.getArguments().size();
        if (kind == Kind.STRING && method.equals("substring") && (count == 1 || count == 2)
                && call.getScope().filter(bindings::original).isPresent()) {
            Removal head = offset(call.getArgument(0));
            return count == 1 ? head : merge(head, tail(call.getArgument(1)));
        }
        if (kind == Kind.LIST && method.equals("copyOf") && count == 1 && JavaApiTypes.staticOwner(call, "java.util.List")) {
            return subList(call.getArgument(0));
        }
        if (kind == Kind.ARRAY && count >= 2 && bindings.original(call.getArgument(0))
                && (method.equals("copyOfRange") || method.equals("copyOf"))
                && JavaApiTypes.staticOwner(call, "java.util.Arrays")) {
            if (method.equals("copyOf") && count <= 3) {
                return tail(call.getArgument(1));
            }
            if (method.equals("copyOfRange") && (count == 3 || count == 4)) {
                return merge(offset(call.getArgument(1)), tail(call.getArgument(2)));
            }
        }
        CopyBindings.Forwarded helper = bindings.delegated(call);
        return helper == null ? Removal.UNKNOWN : new ShrinkingCopy(helper.bindings(), kind).classify(helper.result());
    }

    public Removal subList(Expression value) {
        if (bindings.resolve(value) instanceof MethodCallExpr view && view.getNameAsString().equals("subList")
                && view.getArguments().size() == 2 && view.getScope().filter(bindings::original).isPresent()) {
            return merge(offset(view.getArgument(0)), tail(view.getArgument(1)));
        }
        return Removal.UNKNOWN;
    }

    public Removal merge(Removal head, Removal tail) {
        if (head == Removal.UNKNOWN || tail == Removal.UNKNOWN) {
            return Removal.UNKNOWN;
        }
        return head == Removal.ZERO ? tail : head;
    }

    public Removal offset(Expression value) {
        Expression start = bindings.resolve(value);
        if (kind == Kind.STRING && start instanceof BinaryExpr plus && plus.getOperator() == BinaryExpr.Operator.PLUS
                && IterationBounds.nonNegative(bindings.resolve(plus.getRight())) > 0
                && bindings.resolve(plus.getLeft()) instanceof MethodCallExpr index
                && index.getNameAsString().equals("indexOf") && index.getArguments().size() == 1
                && index.getScope().filter(bindings::original).isPresent()) {
            return Removal.DELIMITER;
        }
        return fixed(start);
    }

    public Removal tail(Expression value) {
        Expression end = bindings.resolve(value);
        if (length(end)) {
            return Removal.ZERO;
        }
        if (end instanceof BinaryExpr minus && minus.getOperator() == BinaryExpr.Operator.MINUS
                && length(bindings.resolve(minus.getLeft()))) {
            return fixed(bindings.resolve(minus.getRight()));
        }
        return Removal.UNKNOWN;
    }

    public static Removal fixed(Expression length) {
        long amount = IterationBounds.nonNegative(length);
        if (amount < 0) {
            return Removal.UNKNOWN;
        }
        return amount == 0 ? Removal.ZERO : Removal.FIXED;
    }

    public boolean length(Expression value) {
        if (kind == Kind.ARRAY) {
            return value instanceof FieldAccessExpr access && access.getNameAsString().equals("length")
                    && bindings.original(access.getScope());
        }
        String expected = kind == Kind.LIST ? "size" : "length";
        return value instanceof MethodCallExpr call && call.getNameAsString().equals(expected)
                && call.getArguments().isEmpty() && call.getScope().filter(bindings::original).isPresent();
    }
}
