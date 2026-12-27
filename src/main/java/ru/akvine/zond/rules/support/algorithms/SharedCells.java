package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

/** Заполнение ссылками само по себе законно. Ищем запись через одну из разделяемых позиций. */
public final class SharedCells {
    private static final Set<String> MUTATORS = Set.of("add", "addAll", "offer", "put", "putAll", "set",
            "append", "insert", "clear", "remove", "removeIf", "delete", "replace", "push",
            "getAndIncrement", "incrementAndGet", "addAndGet", "computeIfAbsent");

    private final MethodCallExpr fill;
    private final VariableDeclarator owner;
    private final long from;
    private final long end;

    private SharedCells(MethodCallExpr fill, VariableDeclarator owner, long from, long end) {
        this.fill = fill;
        this.owner = owner;
        this.from = from;
        this.end = end;
    }

    public static void inspect(Review scan) {
        scan.calls("fill", "nCopies").forEach(call -> {
            SharedCells group = group(call);
            if (group != null && group.end - group.from > 1 && group.from >= 0 && !ConstantValues.isReassigned(group.owner)) {
                group.writes(scan);
            }
        });
    }

    private static SharedCells group(MethodCallExpr call) {
        int count = call.getArguments().size();
        if (count != 2 && count != 4) {
            return null;
        }
        Expression item = LocalTypes.initialExpression(call.getArgument(count - 1));
        if (!item.isArrayCreationExpr() && !item.isObjectCreationExpr()) {
            return null;
        }
        if (call.getNameAsString().equals("nCopies") && count == 2
                && LibrarySymbols.qualified(call, "java.util.Collections")) {
            Node parent = call.getParentNode().orElse(null);
            if (parent instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1
                    && (LibraryTypes.isType(copy.getType(), "java.util.ArrayList")
                    || LibraryTypes.isType(copy.getType(), "java.util.LinkedList"))) {
                parent = copy.getParentNode().orElse(null);
            }
            return parent instanceof VariableDeclarator variable
                    ? new SharedCells(call, variable, 0, number(call.getArgument(0))) : null;
        }
        Expression array = call.getArgument(0);
        if (!call.getNameAsString().equals("fill") || !LibrarySymbols.qualified(call, "java.util.Arrays")
                || !(LocalTypes.aliasRoot(array).orElse(null) instanceof VariableDeclarator variable)
                || !(LocalTypes.initialExpression(array) instanceof ArrayCreationExpr creation)) {
            return null;
        }
        long length = creation.getLevels().get(0).getDimension().map(SharedCells::number)
                .orElseGet(() -> creation.getInitializer().map(values -> (long) values.getValues().size()).orElse(-1L));
        long from = count == 2 ? 0 : number(call.getArgument(1));
        long end = count == 2 ? length : number(call.getArgument(2));
        return end <= length ? new SharedCells(call, variable, from, end) : null;
    }

    private void writes(Review scan) {
        BlockStmt block = fill.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || fill.getEnd().isEmpty()) {
            return;
        }
        for (Node node : block.findAll(Node.class, candidate -> candidate instanceof MethodCallExpr
                || candidate instanceof AssignExpr || candidate instanceof UnaryExpr)) {
            if (node.getBegin().isEmpty() || !node.getBegin().get().isAfter(fill.getEnd().get())
                    || Nodes.isInNestedScope(node, block) || ConstantValues.isUnreachable(node, block)) {
                continue;
            }
            if (node instanceof MethodCallExpr call) {
                if (call.getArguments().stream().anyMatch(this::refersToOwner)
                        || call.getScope().filter(this::refersToOwner).isPresent()
                        && MUTATORS.contains(call.getNameAsString())) {
                    return;
                }
                if (call.getScope().filter(this::shared).isPresent() && MUTATORS.contains(call.getNameAsString())) {
                    report(scan, call);
                    return;
                }
            } else {
                Expression target;
                if (node instanceof AssignExpr assign) {
                    target = assign.getTarget();
                } else if (node instanceof UnaryExpr unary && unary.getOperator().name().contains("CREMENT")) {
                    target = unary.getExpression();
                } else {
                    continue;
                }
                if (target instanceof ArrayAccessExpr slot && refersToOwner(slot.getName())) {
                    return;
                }
                if (target instanceof ArrayAccessExpr cell && shared(cell.getName())
                        || target instanceof FieldAccessExpr field && shared(field.getScope())) {
                    report(scan, target);
                    return;
                }
            }
        }
    }

    private void report(Review scan, Node mutation) {
        scan.report(mutation, "Вызов " + fill.getNameAsString() + "() запоминает один объект для "
                + (end - from) + " позиций. Изменение видно сразу в нескольких местах. "
                + "Создавайте отдельный объект на каждой итерации");
    }

    private boolean shared(Expression receiver) {
        Expression value = LocalTypes.initialExpression(receiver);
        if (value.getBegin().isEmpty() || !value.getBegin().get().isAfter(fill.getEnd().orElseThrow())) {
            return false;
        }
        if (value instanceof ArrayAccessExpr slot && refersToOwner(slot.getName())) {
            return inside(slot.getIndex());
        }
        return value instanceof MethodCallExpr read && read.getNameAsString().equals("get")
                && read.getArguments().size() == 1 && read.getScope().filter(this::refersToOwner).isPresent()
                && inside(read.getArgument(0));
    }

    private boolean refersToOwner(Expression reference) {
        return reference.isNameExpr() && LocalTypes.aliasRoot(reference).orElse(null) == owner;
    }

    private boolean inside(Expression index) {
        long offset = number(index);
        return offset >= from && offset < end;
    }

    private static long number(Expression expression) {
        return SearchInput.literal(expression) instanceof Long offset ? offset : -1;
    }
}
