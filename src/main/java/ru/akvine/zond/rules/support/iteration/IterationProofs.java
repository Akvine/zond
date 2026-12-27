package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Условия, при которых наличие элемента следует из кода до создания итератора. */
public final class IterationProofs {
    private static final Set<String> INSERTIONS = Set.of("add", "addFirst", "addLast", "push");
    private static final Set<String> DERIVED = Set.of("filter", "distinct", "map", "flatMap", "mapMulti", "sorted",
            "limit", "skip", "takeWhile", "dropWhile", "parallel", "sequential", "unordered", "peek");
    private static final Set<String> COLLECTORS = Set.of("toList", "toSet", "toUnmodifiableList", "toUnmodifiableSet");

    private IterationProofs() {
    }

    /** Если вставка не состоялась, противоположная ветвь должна уже гарантировать наличие элемента. */
    public static boolean filled(IterationView view, Node change, MethodCallExpr use) {
        if (!(change instanceof MethodCallExpr call) || !INSERTIONS.contains(call.getNameAsString())
                || call.getScope().isEmpty() || !view.same(IterationView.of(call.getScope().get()))) {
            return false;
        }
        if (!Branches.guardedBeforeOnNormalPath(call, use)) {
            return true;
        }
        IfStmt branch = call.findAncestor(IfStmt.class).orElse(null);
        if (branch == null || !IterationGuards.earlier(branch, use)
                || Branches.guardedBeforeOnNormalPath(branch, use)) {
            return false;
        }
        boolean then = Nodes.isInside(call, branch.getThenStmt());
        Statement selected = then ? branch.getThenStmt() : branch.getElseStmt().orElse(null);
        Statement opposite = then ? branch.getElseStmt().orElse(null) : branch.getThenStmt();
        return selected != null && opposite == null && !Branches.isGuardedOnNormalPath(call, selected)
                && Guards.implies(branch.getCondition(), !then, (condition, outcome) ->
                IterationGuards.nonEmpty(condition, outcome, value -> view.same(IterationView.of(value))));
    }

    /** Непустой результат map/filter/distinct невозможен для пустого исходного потока.
     * Проверка результата до изменения исходника и обратный вывод из пустого результата не подходят. */
    public static boolean derived(IterationView source, Expression checked, Node change) {
        Expression terminal = LocalTypes.initialExpression(checked);
        if (!(terminal instanceof MethodCallExpr call) || !materializes(call)
                || change != null && !IterationGuards.earlier(change, call)
                || !unmodifiedResult(terminal, checked)) {
            return false;
        }
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        for (int depth = 0; depth < 12 && scope instanceof MethodCallExpr part; depth++) {
            if (part.getScope().isEmpty()) {
                return false;
            }
            String name = part.getNameAsString();
            scope = Nodes.unwrap(part.getScope().get());
            if (name.equals("stream") || name.equals("parallelStream")) {
                return part.getArguments().isEmpty() && source.same(IterationView.of(scope));
            }
            if (!DERIVED.contains(name)) {
                return false;
            }
        }
        return false;
    }

    private static boolean materializes(MethodCallExpr terminal) {
        if (terminal.getNameAsString().equals("toList") && terminal.getArguments().isEmpty()) {
            return true;
        }
        return terminal.getNameAsString().equals("collect") && terminal.getArguments().size() == 1
                && terminal.getArgument(0) instanceof MethodCallExpr collector
                && COLLECTORS.contains(collector.getNameAsString()) && collector.getArguments().isEmpty()
                && LibrarySymbols.qualified(collector, "java.util.stream.Collectors");
    }

    private static boolean unmodifiedResult(Expression terminal, Expression checked) {
        if (terminal == checked || terminal instanceof MethodCallExpr call && call.getNameAsString().equals("toList")) {
            return true;
        }
        Node scope = Nodes.enclosingCallable(checked).orElse(null);
        if (scope == null) {
            return false;
        }
        IterationView result = IterationView.of(checked);
        return scope.findFirst(MethodCallExpr.class, operation -> IterationHistory.writes(operation)
                && IterationGuards.earlier(terminal, operation) && IterationGuards.earlier(operation, checked)
                && operation.getScope().filter(receiver -> result.same(IterationView.of(receiver))).isPresent()).isEmpty();
    }

    /** Короткая сводка для локального предиката. Каждый успешный выход должен пройти один и тот же барьер. */
    public static boolean predicate(IterationView view, MethodCallExpr test, boolean outcome) {
        if (test.getArguments().size() != 1 || test.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
            return false;
        }
        IterationOrigin actual = IterationView.of(test.getArgument(0)).origin();
        IterationOrigin target = view.origin();
        if (actual.owner() != target.owner()) {
            return false;
        }
        TypeDeclaration<?> owner = test.findAncestor(TypeDeclaration.class).orElse(null);
        MethodDeclaration method = owner == null ? null : MethodCalls.findCallee(test, owner).orElse(null);
        if (method == null || !(method.isPrivate() || method.isStatic() || method.isFinal())
                || method.getParameters().size() != 1 || method.getBody().isEmpty()) {
            return false;
        }
        Parameter input = method.getParameter(0);
        BlockStmt body = method.getBody().get();
        if (body.getStatements().isEmpty() || ConstantValues.isReassigned(input)
                || body.findFirst(AssignExpr.class).isPresent()
                || body.findFirst(MethodCallExpr.class, IterationHistory::writes).isPresent()) {
            return false;
        }
        Statement first = body.getStatement(0);
        Expression guard;
        boolean expected;
        if (first instanceof ReturnStmt result && result.getExpression().isPresent()) {
            guard = result.getExpression().get();
            expected = outcome;
        } else if (first instanceof IfStmt branch && rejects(branch.getThenStmt(), outcome)) {
            guard = branch.getCondition();
            expected = false;
        } else {
            return false;
        }
        return Guards.implies(guard, expected, (condition, truth) ->
                IterationGuards.nonEmpty(condition, truth, checked -> {
                    IterationOrigin internal = IterationView.of(checked).origin();
                    return internal.owner() == input && target.path().equals(actual.path() + internal.path());
                }));
    }

    private static boolean rejects(Statement branch, boolean outcome) {
        Statement statement = branch;
        if (branch instanceof BlockStmt block && block.getStatements().size() == 1) {
            statement = block.getStatement(0);
        }
        return statement instanceof ReturnStmt result && result.getExpression().filter(Expression::isBooleanLiteralExpr)
                .map(value -> value.asBooleanLiteralExpr().getValue() != outcome).orElse(false);
    }
}
