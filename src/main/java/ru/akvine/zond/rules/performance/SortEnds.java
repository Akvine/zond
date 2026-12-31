package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.Set;

/** Все наблюдения через локальные ссылки должны сохраняться после замены сортировки поиском экстремума. */
public final class SortEnds {
    private final OwnedSort owned;
    private final Set<Node> aliases = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Set<String> PREPARATION = Set.of("add", "addAll", "addFirst", "addLast", "set", "remove",
            "removeFirst", "removeLast", "clear", "ensureCapacity", "get", "getFirst", "getLast", "contains",
            "indexOf", "toArray", "clone");
    private static final Set<String> EAGER = Set.of("count", "toList", "toArray", "collect", "reduce",
            "anyMatch", "allMatch", "noneMatch", "min", "max", "sum", "average", "findFirst", "findAny");

    public SortEnds(OwnedSort owned) {
        this.owned = owned;
        this.aliases.add(owned.local());
    }

    public enum End {
        FIRST, LAST, IGNORE, OTHER
    }

    /** Индекс в виде константы, смещения от размера или неизменяемой границы диапазона. */
    public record Position(Node base, long offset) {
        public boolean matches(Position boundary, int adjustment) {
            return boundary != null && base == boundary.base && offset == boundary.offset + adjustment;
        }
    }

    public Set<End> reads() {
        MethodCallExpr site = owned.sort().site();
        Set<End> result = EnumSet.noneOf(End.class);
        for (NameExpr use : owned.owner().findAll(NameExpr.class)) {
            if (!aliases.contains(LocalTypes.findDeclaration(use).orElse(null)) || ConstantValues.isUnreachable(use, null)
                    || Branches.areExclusive(site, use)) {
                continue;
            }
            if (Nodes.isInside(use, site)) {
                Expression comparator = owned.sort().comparator();
                if (comparator != null && (comparator == use || Nodes.isInside(use, comparator))) {
                    return Set.of();
                }
                continue;
            }
            if (Nodes.isInNestedScope(use, owned.owner())) {
                return Set.of();
            }
            End end = access(enclosing(use), Evidence.before(use, site), 0);
            if (end == End.OTHER) {
                return Set.of();
            }
            if (end != End.IGNORE) {
                result.add(end);
            }
        }
        return result;
    }

    public static Expression enclosing(Expression value) {
        Expression current = value;
        while (current.getParentNode().orElse(null) instanceof EnclosedExpr outer) {
            current = outer;
        }
        return current;
    }

    public End access(Expression value, boolean earlier, int depth) {
        if (depth >= 12) {
            return End.OTHER;
        }
        Node parent = value.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator alias && alias.getInitializer().orElse(null) == value
                && alias.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                && !ConstantValues.isReassigned(alias)) {
            aliases.add(alias);
            return End.IGNORE;
        }
        if (parent instanceof FieldAccessExpr field && field.getNameAsString().equals("length")) {
            return End.IGNORE;
        }
        if (parent instanceof ArrayAccessExpr read && read.getName() == value) {
            if (earlier) {
                return End.IGNORE;
            }
            Expression access = enclosing(read);
            Node context = access.getParentNode().orElse(null);
            if (context instanceof AssignExpr change && change.getTarget() == access
                    || context instanceof UnaryExpr update && ArgumentWrites.step(update)) {
                return End.OTHER;
            }
            return index(read.getIndex());
        }
        if (earlier && (parent instanceof ForEachStmt loop && loop.getIterable() == value
                || parent instanceof ObjectCreationExpr copy && copy.getAnonymousClassBody().isEmpty()
                && LinearSources.listType(copy.getType()))) {
            return End.IGNORE;
        }
        if (parent instanceof MethodCallExpr wrapper && !wrapper.getArguments().isEmpty()
                && wrapper.getArgument(0) == value) {
            if (OwnedSort.wrapper(wrapper) || wrapper.getNameAsString().equals("unmodifiableList")
                    && LibrarySymbols.on(wrapper, "java.util.Collections")) {
                return access(enclosing(wrapper), earlier, depth + 1);
            }
            if (earlier && wrapper.getNameAsString().equals("copyOf") && LibrarySymbols.on(wrapper, "java.util.List")) {
                return End.IGNORE;
            }
        }
        if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != value) {
            return End.OTHER;
        }
        if (Evidence.named(call, "size", "isEmpty")) {
            return End.IGNORE;
        }
        if (earlier) {
            if (Evidence.named(call, "stream", "parallelStream")
                    && Nodes.outerCall(call) instanceof MethodCallExpr terminal && EAGER.contains(terminal.getNameAsString())
                    && Evidence.before(terminal, owned.sort().site())) {
                return End.IGNORE;
            }
            return PREPARATION.contains(call.getNameAsString()) ? End.IGNORE : End.OTHER;
        }
        if (call.getNameAsString().equals("get") && call.getArguments().size() == 1) {
            return index(call.getArgument(0));
        }
        if (!call.getArguments().isEmpty()) {
            return End.OTHER;
        }
        return switch (call.getNameAsString()) {
            case "getFirst", "peek", "peekFirst", "element", "firstElement" -> End.FIRST;
            case "getLast", "peekLast", "lastElement" -> End.LAST;
            case "iterator", "listIterator" -> immediateRead(call, "next") ? End.FIRST : End.OTHER;
            case "stream", "parallelStream" -> immediateRead(call, "findFirst") ? End.FIRST : End.OTHER;
            case "reversed" -> immediateRead(call, "getFirst") ? End.LAST
                    : immediateRead(call, "getLast") ? End.FIRST : End.OTHER;
            default -> End.OTHER;
        };
    }

    public static boolean immediateRead(MethodCallExpr start, String name) {
        return start.getParentNode().orElse(null) instanceof MethodCallExpr read
                && read.getScope().orElse(null) == start && read.getNameAsString().equals(name)
                && read.getArguments().isEmpty();
    }

    public End index(Expression index) {
        Position actual = position(index, 0);
        if (actual == null) {
            return End.OTHER;
        }
        InPlaceSort sort = owned.sort();
        Position lower = sort.from() == null ? new Position(null, 0) : position(sort.from(), 0);
        Position upper = sort.to() == null ? new Position(owned.local(), 0) : position(sort.to(), 0);
        if (actual.matches(lower, 0)) {
            return End.FIRST;
        }
        return actual.matches(upper, -1) ? End.LAST : End.OTHER;
    }

    public Position position(Expression input, int depth) {
        if (depth >= 6) {
            return null;
        }
        Expression current = LocalTypes.initialExpression(input);
        long value = IterationBounds.nonNegative(current);
        if (value >= 0) {
            return new Position(null, value);
        }
        Expression source = GuardedSize.receiver(current);
        if (source != null && aliases.contains(LocalTypes.findDeclaration(source).orElse(null))
                && (!(current instanceof MethodCallExpr size) || size.getNameAsString().equals("size")
                && !Evidence.before(current, owned.sort().site()))) {
            return new Position(owned.local(), 0);
        }
        if (current instanceof BinaryExpr offset && (offset.getOperator() == BinaryExpr.Operator.MINUS
                || offset.getOperator() == BinaryExpr.Operator.PLUS)) {
            long delta = IterationBounds.nonNegative(offset.getRight());
            Position origin = position(offset.getLeft(), depth + 1);
            if (origin != null && delta >= 0 && delta <= Integer.MAX_VALUE) {
                long shift = offset.getOperator() == BinaryExpr.Operator.MINUS ? -delta : delta;
                return new Position(origin.base(), origin.offset() + shift);
            }
        }
        Node declared = LocalTypes.findDeclaration(input).orElse(null);
        return declared == null || ConstantValues.isReassigned(declared) ? null : new Position(declared, 0);
    }
}
