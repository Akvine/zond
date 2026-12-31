package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import ru.akvine.zond.rules.support.CollectionProperty;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationMemo;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Для равных пачек меняется смещение, но размер принимает не более двух значений с учётом остатка. */
public final class BatchKey {
    private static final Set<String> READS = Set.of("size", "get", "getFirst", "getLast", "isEmpty",
            "contains", "indexOf", "lastIndexOf", "hashCode", "equals");

    private BatchKey() {
    }

    public static boolean bounded(Expression expression, Node loop, int depth) {
        if (depth >= 12) {
            return false;
        }
        Expression value = Nodes.unwrap(expression);
        if (IterationMemo.stableKey(value, loop)) {
            return true;
        }
        if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            return bounded(binary.getLeft(), loop, depth + 1) && bounded(binary.getRight(), loop, depth + 1);
        }
        if (value.isNameExpr()) {
            return LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer)
                    .filter(initial -> bounded(initial, loop, depth + 1)).isPresent();
        }
        if (!(value instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return false;
        }
        Expression receiver = Nodes.unwrap(call.getScope().get());
        if (call.getArguments().size() == 1 && (call.getNameAsString().equals("valueOf")
                && LibrarySymbols.on(call, "java.lang.String") || call.getNameAsString().equals("toString")
                && (LibrarySymbols.on(call, "java.lang.Integer") || LibrarySymbols.on(call, "java.lang.Long")))) {
            return bounded(call.getArgument(0), loop, depth + 1);
        }
        if (!call.getArguments().isEmpty()) {
            return false;
        }
        if (call.getNameAsString().equals("getName")) {
            return fixedClass(receiver, loop);
        }
        if (!call.getNameAsString().equals("size") || !LinearSources.isList(receiver)) {
            return false;
        }
        if (LocalTypes.initialExpression(receiver) instanceof MethodCallExpr slice
                && slice.getNameAsString().equals("subList") && slice.getArguments().size() == 2
                && slice.getScope().isPresent() && loop instanceof ForStmt counter) {
            return pageSize(counter, slice, call);
        }
        return fixedSize(receiver, loop, null);
    }

    public static boolean fixedClass(Expression receiver, Node loop) {
        CollectionProperty read = CollectionProperty.read(receiver);
        if (read == null || Nodes.isInside(read.owner(), loop) || ConstantValues.isReassigned(read.owner())
                || !LibraryTypes.compatible(read.type(), "java.lang.Class")) {
            return false;
        }
        return read.path().stream().allMatch(member -> member.getParentNode().orElse(null) instanceof RecordDeclaration
                || member.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isFinal());
    }

    public static boolean pageSize(ForStmt loop, MethodCallExpr slice, MethodCallExpr use) {
        Expression collection = slice.getScope().orElseThrow();
        Node input = LocalTypes.aliasRoot(collection).orElse(null);
        Expression limit = LocalTypes.initialExpression(slice.getArgument(1));
        if (input == null || !DisjointSlices.once(slice, use, input) || !fixedSize(collection, loop, slice)
                || !(limit instanceof MethodCallExpr min) || !min.getNameAsString().equals("min")
                || min.getArguments().size() != 2 || !LibrarySymbols.on(min, "java.lang.Math")
                || !readOnlySlice(slice, loop)) {
            return false;
        }
        for (Expression argument : min.getArguments()) {
            if (Nodes.unwrap(argument) instanceof MethodCallExpr size && size.getNameAsString().equals("size")
                    && size.getArguments().isEmpty() && size.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == input) {
                return true;
            }
        }
        return false;
    }

    public static boolean fixedSize(Expression list, Node loop, MethodCallExpr page) {
        Node source = LocalTypes.aliasRoot(list).orElse(null);
        if (source == null || Nodes.isInside(source, loop) || ConstantValues.isReassigned(source)) {
            return false;
        }
        for (NameExpr use : loop.findAll(NameExpr.class)) {
            if (LocalTypes.aliasRoot(use).orElse(null) != source) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call) || call.getScope().orElse(null) != use
                    || call != page && !READS.contains(call.getNameAsString())
                    && !(page == null && call.getNameAsString().equals("subList") && readOnlySlice(call, loop))) {
                return false;
            }
        }
        return true;
    }

    public static boolean readOnlySlice(MethodCallExpr slice, Node loop) {
        if (slice.getParentNode().orElse(null) instanceof MethodCallExpr size
                && size.getScope().orElse(null) == slice && size.getNameAsString().equals("size")) {
            return true;
        }
        if (!(slice.getParentNode().orElse(null) instanceof VariableDeclarator local)
                || ConstantValues.isReassigned(local)) {
            return false;
        }
        for (NameExpr use : loop.findAll(NameExpr.class)) {
            if (!use.getNameAsString().equals(local.getNameAsString()) || LocalTypes.findDeclaration(use).orElse(null) != local) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof MethodCallExpr call && call.getScope().orElse(null) == use
                    && READS.contains(call.getNameAsString())) {
                continue;
            }
            if (!(parent instanceof ForEachStmt each) || each.getIterable() != use) {
                return false;
            }
        }
        return true;
    }
}
