package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.CollectionChanges;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PageBounds;
import ru.akvine.zond.rules.support.QueryOptions;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Записи в тот же объект до передачи списка в запрос. После clear() прежние добавления теряют силу. */
public record InListWrites(boolean cleared, List<Expression> sources) {
    private static final Set<String> ADD = Set.of("add", "addFirst", "addLast", "offer", "push");
    private static final InListWrites EMPTY = new InListWrites(false, List.of());

    public static boolean unchanged(Expression list, Node proof, Node use) {
        Node scope = Nodes.enclosingCallable(use).orElse(null);
        if (scope == null || scope.findFirst(AssignExpr.class, change -> Evidence.between(proof, change, use)
                && InListLimits.same(change.getTarget(), list)).isPresent()) {
            return false;
        }
        if (scope.findFirst(MethodCallExpr.class, call -> (call.getNameAsString().equals("addAll")
                || ADD.contains(call.getNameAsString())) && Evidence.between(proof, call, use)
                && call.getScope().filter(receiver -> same(receiver, list)).isPresent()).isPresent()) {
            return false;
        }
        return scope.findFirst(MethodReferenceExpr.class, ref -> ADD.contains(ref.getIdentifier())
                && Evidence.between(proof, ref, use) && applies(ref, list)).isEmpty();
    }

    public static boolean same(Expression receiver, Expression input) {
        if (input.isNameExpr() && receiver.isNameExpr()) {
            if (InListLimits.same(receiver, input) && LocalTypes.findDeclaration(input)
                    .filter(variable -> !ConstantValues.isReassigned(variable)).isPresent()) {
                return true;
            }
            return CollectionChanges.same(receiver, input);
        }
        return InListLimits.same(receiver, input) || CollectionChanges.same(receiver, input)
                || receiver.isMethodCallExpr() && input.isMethodCallExpr()
                && PageBounds.same(receiver, input);
    }

    public static boolean applies(MethodReferenceExpr ref, Expression input) {
        String name = MethodReferences.receiverName(ref);
        Node declaration = name.isEmpty() ? null : LocalTypes.findDeclaration(ref, name).orElse(null);
        if (declaration == null) {
            return same(ref.getScope(), input);
        }
        if (LocalTypes.findDeclaration(input).orElse(null) == declaration
                || LocalTypes.aliasRoot(input).orElse(null) == declaration) {
            return true;
        }
        return declaration instanceof VariableDeclarator alias && !ConstantValues.isReassigned(alias)
                && alias.getInitializer().filter(receiver -> same(receiver, input)).isPresent();
    }

    public static InListWrites before(Expression list) {
        Node scope = Nodes.enclosingCallable(list).orElse(null);
        Node declaration = LocalTypes.findDeclaration(list).orElse(null);
        if (scope == null || declaration == null) {
            return EMPTY;
        }
        Node barrier = declaration;
        for (AssignExpr write : scope.findAll(AssignExpr.class)) {
            if (InListLimits.same(write.getTarget(), list) && Evidence.before(write, list)
                    && !Branches.isConditionalWithin(write, scope)) {
                barrier = write;
            }
        }
        return between(scope, list, barrier, list);
    }

    public static InListWrites between(Node scope, Expression list, Node barrier, Node use) {
        boolean cleared = false;
        List<Expression> inputs = new ArrayList<>();
        for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            if (!(name.equals("clear") || name.equals("addAll") || ADD.contains(name))
                    || call.getScope().isEmpty() || !Evidence.between(barrier, call, use)
                    || !same(call.getScope().get(), list) || ConstantValues.isUnreachable(call, null)) {
                continue;
            }
            if (name.equals("clear") && (!Branches.isConditionalWithin(call, scope)
                    || use instanceof MethodCallExpr invocation && QueryOptions.dominates(call, invocation))) {
                inputs.clear();
                barrier = call;
                cleared = true;
            } else if (name.equals("addAll") && !call.getArguments().isEmpty()) {
                call.getArguments().getLast().ifPresent(inputs::add);
            } else if (ADD.contains(name)) {
                Expression source = repeatedInput(call);
                if (source != null) {
                    inputs.add(source);
                }
            }
        }
        for (MethodReferenceExpr ref : scope.findAll(MethodReferenceExpr.class)) {
            if (ADD.contains(ref.getIdentifier()) && Evidence.between(barrier, ref, use)
                    && applies(ref, list) && !ConstantValues.isUnreachable(ref, null)) {
                MethodReferences.perElementOperation(ref).flatMap(MethodCallExpr::getScope).ifPresent(inputs::add);
            }
        }
        return new InListWrites(cleared, List.copyOf(inputs));
    }

    public static Expression repeatedInput(MethodCallExpr call) {
        Node loop = Loops.enclosingIteration(call).orElse(null);
        if (loop == null || Loops.endsIteration(call) || IterationUse.of(call) == IterationUse.ONCE) {
            return null;
        }
        if (loop instanceof ForEachStmt each) {
            return each.getIterable();
        }
        if (loop instanceof LambdaExpr lambda && lambda.getParentNode().orElse(null) instanceof MethodCallExpr use) {
            return use.getScope().orElse(null);
        }
        return null;
    }
}
