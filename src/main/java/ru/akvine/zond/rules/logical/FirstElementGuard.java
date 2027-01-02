package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.nodeTypes.SwitchNode;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.EmptyPredicates;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SizeAssertions;
import ru.akvine.zond.rules.support.StreamContract;
import ru.akvine.zond.rules.support.Types;

import java.util.Optional;
import java.util.Set;

/** Для get(0) важны направление ветки и то, что после проверки список не опустел. */
public final class FirstElementGuard {
    private static final Set<String> UTILITIES = Set.of("ArrayUtils", "ObjectUtils", "CollectionUtils");
    private static final Set<String> PASS_THROUGH = Set.of("limit", "skip", "sequential", "unordered", "parallel");
    private static final Set<String> FILLS = Set.of("add", "addFirst", "addLast", "push");

    private final ListIdentity list;
    private final Node access;
    private final boolean array;

    private FirstElementGuard(ListIdentity list, Node access, boolean array) {
        this.list = list;
        this.access = access;
        this.array = array;
    }

    public static boolean proven(Expression collection, Node access, boolean array) {
        ListIdentity identity = ListIdentity.of(collection);
        if (identity == null) {
            return false;
        }
        FirstElementGuard guard = new FirstElementGuard(identity, access, array);
        return Guards.isProven(access, guard::sufficient, guard::assertion)
                || guard.switchCase() || guard.filtered();
    }

    /** Проверяем достижимость ветки именно для размера ноль, включая переходы без break. */
    private boolean switchCase() {
        Node boundary = Nodes.enclosingCallable(access).orElse(null);
        for (Node node = access; node != null && node != boundary; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr) {
                break;
            }
            if (node instanceof SwitchEntry entry && entry.getParentNode().orElse(null) instanceof SwitchNode choice
                    && size(choice.getSelector()) && ConstantValues.liveEntries(choice, Optional.of(0))
                    .filter(zero -> zero.stream().noneMatch(current -> current == entry)).isPresent()) {
                return true;
            }
        }
        return false;
    }

    public static boolean unchangedSinceBinding(Expression collection, Node access) {
        ListIdentity identity = ListIdentity.of(collection);
        return identity != null && new FirstElementGuard(identity, access, false).unchanged(identity.root());
    }

    private boolean assertion(MethodCallExpr check) {
        boolean added = !array && FILLS.contains(check.getNameAsString()) && !check.getArguments().isEmpty()
                && check.getScope().filter(this::same).isPresent();
        return (added || SizeAssertions.atLeast(check, 1, this::same, this::size)) && unchanged(check);
    }

    private boolean sufficient(Expression condition, boolean truth) {
        if (condition instanceof BinaryExpr test) {
            return MinimumLength.atLeast(test, truth, this::size, 1, true)
                    || !array && test.getOperator() != BinaryExpr.Operator.OR && test.getOperator() != BinaryExpr.Operator.AND
                    && (readsElement(test.getLeft()) || readsElement(test.getRight()));
        }
        if (!(condition instanceof MethodCallExpr call)) {
            return false;
        }
        String method = call.getNameAsString();
        if (!(truth ? method.equals("isNotEmpty") : method.equals("isEmpty"))) {
            return !array && readsElement(call);
        }
        if (call.getArguments().size() == 1 && same(call.getArgument(0))) {
            EmptyPredicates predicate = EmptyPredicates.resolve(call);
            boolean recognized = predicate.sizeTest() && predicate.positiveWhenEmpty() != truth;
            // У отдельного фрагмента исходника может отсутствовать импорт библиотечного помощника.
            return (recognized || unresolvedUtility(call)) && unchanged(call);
        }
        if (!call.getArguments().isEmpty()) {
            return false;
        }
        Expression scope = call.getScope().orElse(null);
        if (scope != null && !scope.isThisExpr()) {
            return !array && same(scope) && unchanged(call);
        }
        MethodDeclaration helper = CallFrame.declared(call);
        if (helper == null || helper.getBody().isEmpty() || helper.getBody().get().getStatements().size() != 1
                || !(helper.getBody().get().getStatement(0) instanceof ReturnStmt result)) {
            return false;
        }
        return result.getExpression().filter(value -> Guards.implies(value, truth, this::fieldGuard)).isPresent()
                && unchanged(call);
    }

    /** Проверка в filter относится к следующему потребителю того же элемента. map, flatMap и peek рвут доказательство. */
    public boolean filtered() {
        if (array || !(list.root() instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof LambdaExpr)
                || ConstantValues.isReassigned(parameter)) {
            return false;
        }
        for (MethodCallExpr step : ElementTypes.passedBy(parameter)) {
            if (step.getNameAsString().equals("filter") && step.getArguments().size() == 1) {
                if (!StreamContract.onStream(step) || !unchanged(step.getArgument(0))) {
                    return false;
                }
                Expression predicate = Nodes.unwrap(step.getArgument(0));
                if (predicate instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                        && lambda.getExpressionBody().isPresent() && !ConstantValues.isReassigned(lambda.getParameter(0))) {
                    FirstElementGuard tested = new FirstElementGuard(
                            new ListIdentity(lambda.getParameter(0), null, null, false), access, false);
                    return Guards.implies(lambda.getExpressionBody().get(), true, tested::sufficient);
                }
                return predicate instanceof MethodCallExpr not && not.getNameAsString().equals("not")
                        && not.getArguments().size() == 1 && LibrarySymbols.qualified(not, "java.util.function.Predicate")
                        && not.getArgument(0) instanceof MethodReferenceExpr reference
                        && reference.getIdentifier().equals("isEmpty") && reference.getScope().isTypeExpr()
                        && (LibraryTypes.isType(reference.getScope().asTypeExpr().getType(), "java.util.List")
                        || LibraryTypes.isType(reference.getScope().asTypeExpr().getType(), "java.util.Collection"));
            }
            if (!PASS_THROUGH.contains(step.getNameAsString())) {
                return false;
            }
        }
        return false;
    }

    /** В этой ветке чтение уже состоялось. За пределы ?: и короткого замыкания вывод не переносится. */
    private boolean readsElement(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        while (value instanceof MethodCallExpr call && call.getScope().isPresent()) {
            Expression receiver = Nodes.unwrap(call.getScope().get());
            if (call.getNameAsString().equals("get") && call.getArguments().size() == 1 && same(receiver)) {
                return unchanged(call);
            }
            value = receiver;
        }
        return false;
    }

    public static boolean unresolvedUtility(MethodCallExpr check) {
        Expression scope = check.getScope().orElse(null);
        if (scope == null || !scope.isNameExpr() || !UTILITIES.contains(scope.asNameExpr().getNameAsString())
                || Types.isDeclaredInProject(check) || LocalTypes.findDeclaration(scope).isPresent()) {
            return false;
        }
        String name = scope.asNameExpr().getNameAsString();
        return ProjectDeclarations.of(check).find(name, check).isEmpty()
                && check.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(imported -> !imported.isAsterisk() && imported.getNameAsString().endsWith("." + name));
    }

    private boolean fieldGuard(Expression value, boolean truth) {
        if (value instanceof BinaryExpr binary) {
            return MinimumLength.atLeast(binary, truth, expression -> same(receiver(expression)), 1, true);
        }
        return !truth && value instanceof MethodCallExpr check && check.getNameAsString().equals("isEmpty")
                && check.getArguments().isEmpty() && check.getScope().filter(this::same).isPresent();
    }

    private boolean size(Expression expression) {
        Expression measurement = LocalTypes.initialExpression(expression);
        return same(receiver(measurement)) && unchanged(measurement);
    }

    private Expression receiver(Expression measurement) {
        if (array) {
            return MinimumLength.measuredArray(measurement);
        }
        return measurement instanceof MethodCallExpr call && call.getNameAsString().equals("size")
                && call.getArguments().isEmpty() ? call.getScope().orElse(null) : null;
    }

    private boolean same(Expression source) {
        return list.same(source);
    }

    private boolean unchanged(Node check) {
        Node scope = Nodes.localBindingScope(access).orElse(null);
        if (scope == null || !Nodes.isInside(check, scope)) {
            return false;
        }
        Node loop = Nodes.enclosingLoop(access).orElse(null);
        if (scope.findFirst(AssignExpr.class, write -> GuardedSize.intervenes(write, check, access, loop)
                && list.replaces(write.getTarget()) && (array || !ListCopies.preservesFirst(write, list))).isPresent()) {
            return false;
        }
        return array || scope.findFirst(MethodCallExpr.class, call ->
                GuardedSize.intervenes(call, check, access, loop) && list.canEmpty(call)).isEmpty();
    }
}
