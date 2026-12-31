package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.TryStmt;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.BiPredicate;

/** Верхняя граница числа выполнений тела под условием. Неизвестный результат может вновь оставить null. */
public enum IterationUse {
    REPEATED, ONCE, NULL_DEPENDENT, EXIT_DEPENDENT;

    public boolean conditional() {
        return this == NULL_DEPENDENT || this == EXIT_DEPENDENT;
    }

    public static IterationUse of(Node site) {
        Node loop = Loops.enclosingIteration(site).orElse(null);
        if (loop == null) {
            return REPEATED;
        }
        IterationUse memoized = IterationMemo.of(site, loop);
        if (memoized != REPEATED) {
            return memoized;
        }
        if (loop instanceof ForEachStmt each && GuardedSize.sourceAtMost(each.getIterable(), each, 1)
                && LinearSources.isCollection(each.getIterable())
                && (!CodeContexts.isRepeatedOverData(loop) || GuardedSize.sourceAtMost(each.getIterable(), each, 0))) {
            return ONCE;
        }
        if (loop instanceof LambdaExpr || CodeContexts.isRepeatedOverData(loop)) {
            return REPEATED;
        }
        if (guardLimit(site, loop, 1)) {
            return ONCE;
        }
        IterationUse marker = markerUse(site, loop);
        return marker == REPEATED && loop instanceof ForEachStmt each ? IterationExit.after(site, each) : marker;
    }

    /** Проверки стоимости могут пропустить маленький префикс. Для JDBC и корректности важен и второй вызов. */
    public static boolean small(Node site) {
        Node loop = Loops.enclosingIteration(site).orElse(null);
        if (loop == null || IterationMemo.of(site, loop) == ONCE) {
            return true;
        }
        return !(loop instanceof LambdaExpr) && !CodeContexts.isRepeatedOverData(loop)
                && (guardLimit(site, loop, IterationBounds.SMALL_INPUT) || markerUse(site, loop) == ONCE
                || loop instanceof ForEachStmt each && IterationExit.after(site, each) == ONCE);
    }

    public static boolean guardLimit(Node site, Node loop, int maximum) {
        IterationIndex index = IterationIndex.of(loop);
        return singleGuard(site, (test, expected) -> {
            if (!(test instanceof BinaryExpr comparison) || !Nodes.isInside(test, loop)) {
                return false;
            }
            return index != null && Nodes.isInside(site, index.body()) && Nodes.isInside(test, index.body())
                    && index.atMost(comparison, expected, maximum)
                    || IterationValues.atMostOnce(loop, index, comparison, expected);
        });
    }

    public static IterationUse markerUse(Node site, Node loop) {
        if (singleGuard(site, (test, expected) -> marker(site, loop, test, expected) == ONCE)) {
            return ONCE;
        }
        return singleGuard(site, (test, expected) -> marker(site, loop, test, expected) == NULL_DEPENDENT)
                ? NULL_DEPENDENT : REPEATED;
    }

    /** Для i == 2 || i == 4 обе части выбирают одну позицию, но эти позиции разные. */
    public static boolean singleGuard(Node site, BiPredicate<Expression, Boolean> condition) {
        Set<Expression> matches = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean guarded = Guards.guardedByBranch(site, (test, expected) -> {
            if (!condition.test(test, expected)) {
                return false;
            }
            matches.add(test);
            return true;
        });
        if (!guarded || matches.size() == 1) {
            return guarded;
        }
        for (Expression candidate : matches) {
            if (Guards.guardedByBranch(site, (test, expected) -> test == candidate && condition.test(test, expected))) {
                return true;
            }
        }
        return false;
    }

    public static IterationUse marker(Node site, Node loop, Expression test, boolean expected) {
        if (!Nodes.isInside(test, loop)) {
            return REPEATED;
        }
        Expression variable = test;
        boolean nullTest = test instanceof BinaryExpr;
        if (test instanceof BinaryExpr condition) {
            if (condition.getOperator() != (expected ? BinaryExpr.Operator.EQUALS : BinaryExpr.Operator.NOT_EQUALS)) {
                return REPEATED;
            }
            if (condition.getLeft().isNullLiteralExpr()) {
                variable = Nodes.unwrap(condition.getRight());
            } else if (condition.getRight().isNullLiteralExpr()) {
                variable = Nodes.unwrap(condition.getLeft());
            } else {
                return IterationFlag.changedOnce(site, loop, condition) ? ONCE : REPEATED;
            }
        }
        if (!variable.isNameExpr() || !(LocalTypes.findDeclaration(variable).orElse(null) instanceof VariableDeclarator v)
                || !(v.getParentNode().orElse(null) instanceof VariableDeclarationExpr) || Nodes.isInside(v, loop)) {
            return REPEATED;
        }
        AssignExpr write = onlyWrite(loop, v);
        if (write == null || !alwaysAssigned(site, write, loop)) {
            return REPEATED;
        }
        Expression result = Nodes.unwrap(write.getValue());
        if (nullTest) {
            return nonNull(result) ? ONCE : result.isNullLiteralExpr() ? REPEATED : NULL_DEPENDENT;
        }
        return result.isBooleanLiteralExpr() && result.asBooleanLiteralExpr().getValue() != expected ? ONCE : REPEATED;
    }

    public static AssignExpr onlyWrite(Node loop, VariableDeclarator variable) {
        AssignExpr write = null;
        for (AssignExpr assign : loop.findAll(AssignExpr.class)) {
            if (LocalTypes.findDeclaration(assign.getTarget()).orElse(null) != variable) {
                continue;
            }
            if (write != null || assign.getOperator() != AssignExpr.Operator.ASSIGN) {
                return null;
            }
            write = assign;
        }
        return write;
    }

    public static boolean alwaysAssigned(Node site, Expression write, Node loop) {
        if (site.findAncestor(TryStmt.class).filter(attempt -> Nodes.isInside(attempt, loop)).isPresent()) {
            return false;
        }
        if (write instanceof AssignExpr assignment
                && (Nodes.isInside(site, assignment.getValue()) || site == assignment.getValue())) {
            return true;
        }
        Statement use = site instanceof Statement statement ? statement : site.findAncestor(Statement.class).orElse(null);
        if (use == null || !use.isExpressionStmt() && !Nodes.isLoop(use)
                || !(use.getParentNode().orElse(null) instanceof BlockStmt block)
                || !(write.getParentNode().orElse(null) instanceof Statement update)
                || update.getParentNode().orElse(null) != block || !update.isExpressionStmt()) {
            return false;
        }
        boolean assigned = false;
        Statement prior = null;
        for (Statement current : block.getStatements()) {
            if (current == use && assigned) {
                return true;
            }
            if (current == update) {
                if (prior == use) {
                    return !Nodes.isLoop(use) || use.findFirst(ContinueStmt.class,
                            jump -> jump.getLabel().isPresent()).isEmpty();
                }
                assigned = true;
            }
            prior = current;
        }
        return false;
    }

    public static boolean nonNull(Expression result) {
        Expression value = Nodes.unwrap(result);
        if (!(value instanceof MethodCallExpr call)) {
            return value.isObjectCreationExpr() || value.isArrayCreationExpr() || value.isLiteralExpr() && !value.isNullLiteralExpr();
        }
        if (MapperFactories.nonNull(call) || JdbcReadResults.notNull(call)
                || Types.resolve(value).filter(type -> type.isPrimitive()).isPresent()
                || primitiveConversion(call)) {
            return true;
        }
        if (Evidence.named(call, "requireNonNull", "requireNonNullElse", "requireNonNullElseGet")
                && LibrarySymbols.on(call, "java.util.Objects")
                || Evidence.named(call, "empty", "of", "ofNullable") && LibrarySymbols.on(call, "java.util.Optional")
                || call.getNameAsString().equals("valueOf") && Set.of("Long", "Integer", "Boolean", "Double")
                .stream().anyMatch(type -> LibrarySymbols.on(call, "java.lang." + type))) {
            return true;
        }
        MethodDeclaration method = Types.declaration(call).orElse(null);
        if (method == null && (call.getScope().isEmpty() || call.getScope().get().isThisExpr())
                && Nodes.enclosingCallable(call).flatMap(Node::getParentNode).orElse(null) instanceof TypeDeclaration<?> owner) {
            method = MethodCalls.findCallee(call, owner).orElse(null);
        }
        return returnsNonNull(method);
    }

    public static boolean primitiveConversion(MethodCallExpr call) {
        if (!call.getArguments().isEmpty() || call.getScope().isEmpty()
                || !Evidence.named(call, "longValue", "doubleValue", "intValue", "floatValue", "shortValue", "byteValue")) {
            return false;
        }
        Expression scope = call.getScope().get();
        String type = LocalTypes.typeOf(scope).orElseGet(() -> JdbcReadResults.scalarType(scope));
        return Set.of("Number", "Long", "Integer", "Double", "Float", "Short", "Byte").contains(type)
                && LibraryTypes.compatible(scope, type, "java.lang." + type);
    }

    public static boolean returnsNonNull(MethodDeclaration method) {
        return method != null && (method.getType().isPrimitiveType()
                || Annotations.hasAny(method, Set.of("NotNull", "NonNull", "Nonnull")));
    }
}
