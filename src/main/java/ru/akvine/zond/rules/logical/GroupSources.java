package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Собирает источники карты даже при выборе из нескольких индексов и захвате в обработчик. */
public final class GroupSources {
    private static final int LIMIT = 12;
    private final Set<VariableDeclarator> maps = Collections.newSetFromMap(new IdentityHashMap<>());
    private final MethodCallExpr get;
    private boolean filled;

    public GroupSources(MethodCallExpr get) {
        this.get = get;
    }

    public static boolean nonEmptyValue(Expression argument, MethodCallExpr use) {
        Expression value = LocalTypes.initialExpression(argument);
        for (int step = 0; step < LIMIT && value.isCastExpr(); step++) {
            value = LocalTypes.initialExpression(value.asCastExpr().getExpression());
        }
        if (!(value instanceof MethodCallExpr call) || !call.getNameAsString().equals("get")
                || call.getArguments().size() != 1 || call.getScope().isEmpty()) {
            return false;
        }
        if (argument.isNameExpr() && !FirstElementGuard.unchangedSinceBinding(argument, use)) {
            return false;
        }
        GroupSources origins = new GroupSources(call);
        return origins.accept(call.getScope().get()) && origins.filled && origins.untouched();
    }

    public boolean accept(Expression source) {
        Expression value = Nodes.unwrap(source);
        // Пустая ссылка не может вернуть список через get. Возможный NPE проверяют другие правила.
        if (value.isNullLiteralExpr()) {
            return true;
        }
        if (value instanceof MethodCallExpr factory) {
            if (!(NonEmptyGroups.grouping(factory) || FilledMap.returnedBy(factory))) {
                return false;
            }
            filled = true;
            return true;
        }
        if (!value.isNameExpr() || !(LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator local)
                || !(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || maps.size() >= LIMIT || !maps.add(local)) {
            return false;
        }
        Node scope = Nodes.localBindingScope(local).orElse(null);
        if (scope == null || local.getInitializer().isPresent() && !accept(local.getInitializer().get())) {
            return false;
        }
        boolean assigned = local.getInitializer().isPresent();
        for (AssignExpr write : scope.findAll(AssignExpr.class, assignment -> FilledMap.refers(assignment.getTarget(), local))) {
            if (write.getOperator() != AssignExpr.Operator.ASSIGN || !accept(write.getValue())) {
                return false;
            }
            assigned = true;
        }
        return assigned;
    }

    public boolean untouched() {
        for (VariableDeclarator local : maps) {
            Node scope = Nodes.localBindingScope(local).orElseThrow();
            if (scope.findFirst(NameExpr.class, use -> FilledMap.refers(use, local) && !safe(use)).isPresent()) {
                return false;
            }
        }
        return true;
    }

    public boolean safe(NameExpr use) {
        Node parent = use.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator alias) {
            return maps.contains(alias);
        }
        if (parent instanceof AssignExpr assignment) {
            return assignment.getTarget() == use || maps.contains(LocalTypes.findDeclaration(assignment.getTarget()).orElse(null));
        }
        if (parent instanceof BinaryExpr test) {
            return test.getLeft().isNullLiteralExpr() || test.getRight().isNullLiteralExpr();
        }
        if (!(parent instanceof MethodCallExpr call)) {
            return false;
        }
        if (call.getScope().orElse(null) == use) {
            return call == get || readsKeys(call);
        }
        MethodDeclaration helper = CallFrame.target(call);
        if (helper == null) {
            return false;
        }
        for (int i = 0; i < call.getArguments().size(); i++) {
            if (call.getArgument(i) == use) {
                Node parameter = helper.getParameter(i);
                return helper.findFirst(NameExpr.class, name -> LocalTypes.findDeclaration(name).orElse(null) == parameter
                        && !(name.getParentNode().orElse(null) instanceof MethodCallExpr read
                        && read.getScope().orElse(null) == name && readsKeys(read))).isEmpty();
            }
        }
        return false;
    }

    public static boolean readsKeys(MethodCallExpr call) {
        return Evidence.named(call, "size", "isEmpty", "containsKey", "keySet");
    }
}
