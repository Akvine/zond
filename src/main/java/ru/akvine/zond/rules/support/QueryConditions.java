package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;

import static ru.akvine.zond.rules.support.QueryFragments.UNKNOWN;
import static ru.akvine.zond.rules.support.QueryFragments.UNREACHABLE;

/** Общие факты для сборки текста, проверки достижимости и привязки значений в DAO. */
public final class QueryConditions {
    private static final int MAX_DEPTH = 32;
    private static final int MAX_TESTS = 2_048;
    private final Map<Node, Long> booleans = new IdentityHashMap<>();
    private final Map<Node, Long> nullTests = new IdentityHashMap<>();
    private final Map<Node, Boolean> readOnly = new IdentityHashMap<>();
    private final Map<Node, Map<String, Node>> accessors = new IdentityHashMap<>();
    private final Map<Node, Expression> arguments;
    private final QueryStringCalls strings;
    private final QueryComparisons comparisons = new QueryComparisons(this);
    private long uncertain;
    private int bits;
    private int steps;

    public QueryConditions(Map<Node, Expression> arguments, QueryStringCalls strings) {
        this.arguments = arguments;
        this.strings = strings;
    }

    public boolean stable(QueryFragments fragments) {
        SymbolicQuery.Path path = fragments.path();
        return (path.conditions() & ~(path.positive() | path.negative()) & uncertain) == 0;
    }

    public long nextBit() {
        return bits >= Long.SIZE ? 0 : 1L << bits++;
    }

    public Optional<QueryFragments> label(Expression selector, Expression label, boolean expected) {
        return comparisons.equal(Nodes.unwrap(selector), Nodes.unwrap(label), expected);
    }

    public QueryFragments guard(QueryFragments value, Expression condition, boolean expected, int depth) {
        if (value == UNREACHABLE) {
            return UNREACHABLE;
        }
        if (depth > MAX_DEPTH || ++steps > MAX_TESTS) {
            return UNKNOWN;
        }
        Expression test = Nodes.unwrap(condition);
        while (test instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            test = Nodes.unwrap(unary.getExpression());
            expected = !expected;
        }
        Optional<Boolean> known = ConstantValues.condition(test);
        if (known.isPresent()) {
            return known.get() == expected ? value : UNREACHABLE;
        }
        if (test instanceof BinaryExpr binary) {
            BinaryExpr.Operator op = binary.getOperator();
            if (op == BinaryExpr.Operator.AND || op == BinaryExpr.Operator.OR) {
                return logical(value, binary, expected, depth);
            }
            if (op == BinaryExpr.Operator.EQUALS || op == BinaryExpr.Operator.NOT_EQUALS) {
                boolean equal = expected == (op == BinaryExpr.Operator.EQUALS);
                Expression left = Nodes.unwrap(binary.getLeft());
                Expression right = Nodes.unwrap(binary.getRight());
                if (left.isNullLiteralExpr() || right.isNullLiteralExpr()) {
                    return predicate(value, left.isNullLiteralExpr() ? right : left, equal, true, depth);
                }
                if (left.isBooleanLiteralExpr() || right.isBooleanLiteralExpr()) {
                    Expression literal = left.isBooleanLiteralExpr() ? left : right;
                    return guard(value, literal == left ? right : left,
                            equal == literal.asBooleanLiteralExpr().getValue(), depth + 1);
                }
            }
        }
        if (test instanceof MethodCallExpr call && call.getArguments().size() == 1
                && (call.getNameAsString().equals("nonNull") || call.getNameAsString().equals("isNull"))
                && call.getScope().filter(scope -> QueryStringCalls.type(scope, "Objects")).isPresent()) {
            return predicate(value, Nodes.unwrap(call.getArgument(0)), expected == call.getNameAsString().equals("isNull"),
                    true, depth);
        }
        Optional<QueryFragments> compared = comparisons.compare(test, expected);
        if (compared.isPresent()) {
            return value.append(compared.get());
        }
        Optional<QueryFragments> emptyPaths = strings.emptiness(test, expected);
        if (emptyPaths.isPresent()) {
            return emptyPaths.get().append(value);
        }
        return predicate(value, test, expected, false, depth);
    }

    public QueryFragments logical(QueryFragments value, BinaryExpr test, boolean expected, int depth) {
        boolean evaluateRight = test.getOperator() == BinaryExpr.Operator.AND;
        QueryFragments before = guard(value, test.getLeft(), evaluateRight, depth + 1);
        QueryFragments after = guard(before, test.getRight(), expected, depth + 1);
        if (evaluateRight == expected) {
            return after;
        }
        return guard(value, test.getLeft(), !evaluateRight, depth + 1).union(after);
    }

    public QueryFragments predicate(QueryFragments value, Expression test, boolean expected, boolean nullCheck, int depth) {
        if (depth > MAX_DEPTH) {
            return UNKNOWN;
        }
        if (nullCheck && (test.isNullLiteralExpr() || test.isStringLiteralExpr())) {
            return test.isNullLiteralExpr() == expected ? value : UNREACHABLE;
        }
        Node key = test;
        if (test instanceof NameExpr) {
            key = LocalTypes.findDeclaration(test).filter(node -> !ConstantValues.isReassigned(node)).orElse(test);
            Expression actual = arguments.get(key);
            if (actual != null) {
                return nullCheck
                        ? predicate(value, Nodes.unwrap(actual), expected, true, depth + 1)
                        : guard(value, actual, expected, depth + 1);
            }
            if (!nullCheck && key instanceof VariableDeclarator local && local.getInitializer().isPresent()
                    && local.getParentNode().filter(FieldDeclaration.class::isInstance).isEmpty()) {
                Expression initial = Nodes.unwrap(local.getInitializer().get());
                if (initial.isNameExpr() || initial.isUnaryExpr() || initial.isBinaryExpr() || initial.isMethodCallExpr()) {
                    return guard(value, initial, expected, depth + 1);
                }
            }
        } else if (test instanceof MethodCallExpr call && property(call)) {
            Expression scope = Nodes.unwrap(call.getScope().orElseThrow());
            Node owner = LocalTypes.findDeclaration(scope).orElse(null);
            if (owner != null && readOnly.computeIfAbsent(owner, this::onlyReads)) {
                key = accessors.computeIfAbsent(owner, ignored -> new HashMap<>())
                        .computeIfAbsent(call.getNameAsString(), ignored -> call);
            }
        }
        Map<Node, Long> tests = nullCheck ? nullTests : booleans;
        long bit = tests.computeIfAbsent(key, ignored -> nextBit());
        if (bit == 0) {
            return UNKNOWN;
        }
        if (key == test && test instanceof MethodCallExpr call && !property(call)) {
            uncertain |= bit;
        }
        return value.under(bit, expected);
    }

    public boolean property(MethodCallExpr call) {
        String name = call.getNameAsString();
        return call.getArguments().isEmpty() && call.getScope().filter(Expression::isNameExpr).isPresent()
                && (name.startsWith("has") || name.startsWith("is") || name.startsWith("get"));
    }

    /** Ключом служит объявление получателя. При записи или передаче ссылки наружу чтения не связываем. */
    public boolean onlyReads(Node declaration) {
        Node scope = Nodes.enclosingCallable(declaration).orElse(null);
        if (scope == null || ConstantValues.isReassigned(declaration)) {
            return false;
        }
        String name = declaration instanceof Parameter parameter ? parameter.getNameAsString()
                : declaration instanceof VariableDeclarator local ? local.getNameAsString() : "";
        for (NameExpr use : scope.findAll(NameExpr.class)) {
            if (use.getNameAsString().equals(name) && LocalTypes.findDeclaration(use).orElse(null) == declaration
                    && (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != use || !property(call))) {
                return false;
            }
        }
        return true;
    }
}
