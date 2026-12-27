package ru.akvine.zond.rules.support.nosql;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.Set;

/** Изменение временной копии IMap и изменение записи внутри EntryProcessor имеют разные правила сохранения. */
public final class HazelcastChanges {
    private static final String PROCESSOR = "com.hazelcast.map.EntryProcessor";
    private static final Set<String> MUTATORS = Set.of("add", "remove", "addAll", "clear", "removeAll",
            "retainAll", "put", "putAll", "set", "sort", "replaceAll", "removeIf", "incrementAndGet",
            "decrementAndGet", "addAndGet", "getAndAdd", "getAndIncrement", "append", "insert");
    private static final Set<String> ON_ENTRY = Set.of("executeOnKey", "executeOnKeys", "executeOnEntries",
            "submitToKey", "submitToKeys");

    private HazelcastChanges() {
    }

    public static boolean lost(MethodCallExpr read, boolean entry) {
        Expression receiver = read.getScope().orElse(null);
        if (receiver == null || (entry ? !processedEntry(receiver) : !HazelcastChecks.map(receiver))) {
            return false;
        }
        Node parent = read.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call) {
            return mutation(call, read) && (!entry || !savedEntry(read, receiver));
        }
        if (!(parent instanceof VariableDeclarator variable)
                || variable.getParentNode().filter(VariableDeclarationExpr.class::isInstance).isEmpty()) {
            return false;
        }
        BlockStmt block = variable.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || entry && savedEntry(read, receiver)) {
            return false;
        }
        boolean changed = false;
        for (NameExpr use : block.findAll(NameExpr.class)) {
            if (!use.getName().equals(variable.getName())
                    || LocalTypes.findDeclaration(use).orElse(null) != variable) {
                continue;
            }
            Node owner = use.getParentNode().orElse(null);
            if (owner instanceof MethodCallExpr call && mutation(call, use)) {
                changed = true;
            } else if (!(owner instanceof BinaryExpr binary && (binary.getLeft().isNullLiteralExpr()
                    || binary.getRight().isNullLiteralExpr()))) {
                // Возврат, передача аргументом, алиас или чтение результата могут быть целью изменения копии.
                return false;
            }
        }
        return changed;
    }

    private static boolean mutation(MethodCallExpr call, Expression target) {
        String name = call.getNameAsString();
        return call.getScope().orElse(null) == target && call.getParentNode().orElse(null) instanceof ExpressionStmt
                && (MUTATORS.contains(name) || name.startsWith("set") && name.length() > 3
                && Character.isUpperCase(name.charAt(3)) && call.getArguments().size() == 1)
                && call.findAncestor(BlockStmt.class).filter(block -> !ConstantValues.isUnreachable(call, block)).isPresent();
    }

    private static boolean processedEntry(Expression receiver) {
        if (!(LocalTypes.aliasRoot(receiver).orElse(null) instanceof Parameter param)) {
            return false;
        }
        Node owner = param.getParentNode().orElse(null);
        if (owner instanceof MethodDeclaration method && method.getNameAsString().equals("process")) {
            return method.findAncestor(ClassOrInterfaceDeclaration.class).stream()
                    .flatMap(type -> type.getImplementedTypes().stream())
                    .anyMatch(type -> LibraryTypes.isType(type, PROCESSOR));
        }
        if (!(owner instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return false;
        }
        Node parent = lambda.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call) {
            return ON_ENTRY.contains(call.getNameAsString()) && (call.getArgument(0) == lambda
                    || call.getArguments().getLast().orElse(null) == lambda) && call.getScope().filter(HazelcastChecks::map).isPresent();
        }
        if (parent instanceof ReturnStmt) {
            return parent.findAncestor(MethodDeclaration.class)
                    .filter(method -> LibraryTypes.isType(method.getType(), PROCESSOR)).isPresent();
        }
        return parent instanceof VariableDeclarator variable && LibraryTypes.isType(variable.getType(), PROCESSOR);
    }

    private static boolean savedEntry(MethodCallExpr read, Expression receiver) {
        Node root = LocalTypes.aliasRoot(receiver).orElse(null);
        if (!(root instanceof Parameter parameter)) {
            return true;
        }
        Node scope = parameter.getParentNode().orElse(null);
        if (scope == null) {
            return true;
        }
        for (NameExpr use : scope.findAll(NameExpr.class)) {
            if (!use.getName().equals(parameter.getName())
                    || LocalTypes.findDeclaration(use).orElse(null) != root) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != use || call != read && !call.getNameAsString().equals("getKey")) {
                return true;
            }
        }
        return false;
    }
}
