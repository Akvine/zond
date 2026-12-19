package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ru.akvine.zond.rules.support.QueryFragments.EMPTY;
import static ru.akvine.zond.rules.support.QueryFragments.UNKNOWN;
import static ru.akvine.zond.rules.support.QueryFragments.UNREACHABLE;

/** Ограничения на один неизменяемый селектор в if, тернарных выражениях и switch. */
public final class QueryComparisons {
    private static final Set<String> INTEGERS = Set.of("byte", "short", "int", "long", "Byte", "Short", "Integer", "Long");
    private final Map<Node, Map<String, Long>> choices = new IdentityHashMap<>();
    private final Map<Node, Map<Long, Long>> bounds = new IdentityHashMap<>();
    private final QueryConditions conditions;

    public QueryComparisons(QueryConditions conditions) {
        this.conditions = conditions;
    }

    public Optional<QueryFragments> compare(Expression test, boolean expected) {
        if (test instanceof MethodCallExpr call && call.getNameAsString().equals("equals")
                && call.getScope().isPresent() && call.getArguments().size() == 1) {
            Expression left = Nodes.unwrap(call.getScope().get());
            Expression right = Nodes.unwrap(call.getArgument(0));
            if (left.isStringLiteralExpr() || right.isStringLiteralExpr()) {
                return left.isStringLiteralExpr() ? equal(right, left, expected) : equal(left, right, expected);
            }
        }
        if (!(test instanceof BinaryExpr binary)) {
            return Optional.empty();
        }
        Expression left = Nodes.unwrap(binary.getLeft());
        Expression right = Nodes.unwrap(binary.getRight());
        BinaryExpr.Operator operator = binary.getOperator();
        if (operator == BinaryExpr.Operator.EQUALS || operator == BinaryExpr.Operator.NOT_EQUALS) {
            if (left.isStringLiteralExpr() || right.isStringLiteralExpr()) {
                return Optional.empty();
            }
            boolean match = expected == (operator == BinaryExpr.Operator.EQUALS);
            return equal(left, right, match).or(() -> equal(right, left, match));
        }
        return switch (operator) {
            case LESS, GREATER, LESS_EQUALS, GREATER_EQUALS -> {
                boolean reverse = !left.isNameExpr();
                Expression variable = reverse ? right : left;
                Expression literal = reverse ? left : right;
                boolean greater = reverse != (operator == BinaryExpr.Operator.GREATER || operator == BinaryExpr.Operator.GREATER_EQUALS);
                boolean strict = operator == BinaryExpr.Operator.GREATER || operator == BinaryExpr.Operator.LESS;
                yield number(variable, literal).map(pair -> threshold(pair.key(), pair.number(), greater == strict, greater == expected));
            }
            default -> Optional.empty();
        };
    }

    public record Comparison(Node key, long number) {}

    public Optional<Comparison> number(Expression variable, Expression literal) {
        if (!variable.isNameExpr() || !(literal.isIntegerLiteralExpr() || literal.isLongLiteralExpr()
                || literal.isUnaryExpr()) || LocalTypes.typeOf(variable).filter(INTEGERS::contains).isEmpty()) {
            return Optional.empty();
        }
        Long number = ConstantOperations.number(literal);
        return number == null ? Optional.empty() : stable(variable).map(key -> new Comparison(key, number));
    }

    public Optional<Node> stable(Expression selector) {
        if (!selector.isNameExpr()) {
            return Optional.empty();
        }
        return LocalTypes.findDeclaration(selector).filter(key -> !ConstantValues.isReassigned(key))
                .filter(key -> key.getParentNode().filter(FieldDeclaration.class::isInstance).isEmpty());
    }

    public Optional<QueryFragments> equal(Expression selector, Expression label, boolean expected) {
        Optional<Comparison> integer = number(selector, label);
        if (integer.isPresent()) {
            Comparison pair = integer.get();
            QueryFragments first = threshold(pair.key(), pair.number(), false, expected);
            QueryFragments last = threshold(pair.key(), pair.number(), true, !expected);
            return Optional.of(expected ? first.append(last) : first.union(last));
        }
        Node key = stable(selector).orElse(null);
        if (key == null) {
            return Optional.empty();
        }
        String type = LocalTypes.typeOf(selector).orElse("");
        String constant;
        if (type.equals("String") && label.isStringLiteralExpr()) {
            constant = label.asStringLiteralExpr().asString();
        } else {
            if (!label.isFieldAccessExpr() && !label.isNameExpr()) {
                return Optional.empty();
            }
            if (label.isFieldAccessExpr() && !label.asFieldAccessExpr().getScope().toString().equals(type)) {
                return Optional.empty();
            }
            constant = label.isFieldAccessExpr() ? label.asFieldAccessExpr().getNameAsString()
                    : label.asNameExpr().getNameAsString();
            boolean declared = ProjectDeclarations.of(selector).find(type, selector)
                    .filter(TypeDeclaration::isEnumDeclaration)
                    .map(declaration -> declaration.asEnumDeclaration().getEntries().stream()
                            .anyMatch(entry -> entry.getNameAsString().equals(constant))).orElse(false);
            if (!declared) {
                return Optional.empty();
            }
        }
        Map<String, Long> options = choices.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
        long bit = options.computeIfAbsent(constant, ignored -> conditions.nextBit());
        if (bit == 0) {
            return Optional.of(UNKNOWN);
        }
        if (!expected) {
            return Optional.of(EMPTY.under(bit, false));
        }
        long excluded = 0;
        for (long other : options.values()) {
            excluded |= other;
        }
        QueryFragments nonNull = conditions.predicate(EMPTY, selector, false, true, 0);
        return Optional.of(nonNull.under(bit, true).under(excluded & ~bit, false));
    }

    /** Нормализация к x >= n и его отрицанию. Более сильное ограничение влечёт все слабые. */
    public QueryFragments threshold(Node key, long number, boolean increment, boolean expected) {
        if (increment && number == Long.MAX_VALUE) {
            return expected ? UNREACHABLE : EMPTY;
        }
        long bound = increment ? number + 1 : number;
        Map<Long, Long> known = bounds.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
        long bit = known.computeIfAbsent(bound, ignored -> conditions.nextBit());
        if (bit == 0) {
            return UNKNOWN;
        }
        long implied = bit;
        for (Map.Entry<Long, Long> other : known.entrySet()) {
            if (expected ? other.getKey() < bound : other.getKey() > bound) {
                implied |= other.getValue();
            }
        }
        return EMPTY.under(implied, expected);
    }
}
