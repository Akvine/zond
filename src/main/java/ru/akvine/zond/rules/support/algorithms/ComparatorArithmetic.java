package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.flow.IntegerFunctions;
import ru.akvine.zond.rules.flow.IntegralRange;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.Set;

/** Проверка знака разности. Сравнение двух длин безопасно, сужение результата до byte может изменить знак. */
public final class ComparatorArithmetic {
    private static final Set<String> COLLECTIONS = Set.of("List", "Set", "Map", "Collection", "Queue", "Deque",
            "ArrayList", "LinkedList", "HashSet", "HashMap", "SortedSet", "SortedMap", "TreeMap", "TreeSet");
    private static final Set<String> TEXT = Set.of("String", "StringBuffer", "StringBuilder", "CharSequence");

    private ComparatorArithmetic() {
    }

    public record Bounds(long low, long high) {
        private static final Bounds NON_NEGATIVE = new Bounds(0, Integer.MAX_VALUE);
        private static final Bounds INT = new Bounds(Integer.MIN_VALUE, Integer.MAX_VALUE);

        public boolean safeDifference(Bounds right, Bounds target) {
            return low - right.high >= target.low && high - right.low <= target.high;
        }
    }

    public static BinaryExpr riskyDifference(Expression returned) {
        return difference(returned, Bounds.INT, 0);
    }

    private static BinaryExpr difference(Expression expression, Bounds target, int depth) {
        if (depth > 12) {
            return null;
        }
        Expression current = LocalTypes.initialExpression(expression);
        if (current instanceof CastExpr cast) {
            Bounds narrowed = smallType(cast.getType().asString());
            Bounds next = narrowed == null ? target : new Bounds(Math.max(target.low(), narrowed.low()),
                    Math.min(target.high(), narrowed.high()));
            return difference(cast.getExpression(), next, depth + 1);
        }
        if (current instanceof ConditionalExpr choice) {
            BinaryExpr then = difference(choice.getThenExpr(), target, depth + 1);
            return then != null ? then : difference(choice.getElseExpr(), target, depth + 1);
        }
        if (!(current instanceof BinaryExpr operation) || operation.getOperator() != BinaryExpr.Operator.MINUS) {
            return null;
        }
        Bounds left = values(operation.getLeft());
        Bounds right = values(operation.getRight());
        if (left != null && right != null && left.safeDifference(right, target)) {
            return null;
        }
        return operation;
    }

    private static Bounds values(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        if (SearchInput.literal(value) instanceof Long constant && constant >= Integer.MIN_VALUE
                && constant <= Integer.MAX_VALUE) {
            return new Bounds(constant, constant);
        }
        if (value instanceof FieldAccessExpr field && field.getNameAsString().equals("length")
                && type(field.getScope()).endsWith("[]")) {
            return Bounds.NON_NEGATIVE;
        }
        if (value instanceof MethodCallExpr call) {
            Bounds range = method(call);
            if (range != null) {
                return range;
            }
        }
        if (value instanceof BinaryExpr binary) {
            Bounds limited = limited(binary);
            if (limited != null) {
                return limited;
            }
        }
        return smallType(type(value));
    }

    private static Bounds method(MethodCallExpr call) {
        String name = call.getNameAsString();
        IntegralRange bounds = IntegerFunctions.range(call);
        if (bounds != null && bounds.min() >= Integer.MIN_VALUE && bounds.max() <= Integer.MAX_VALUE) {
            return new Bounds(bounds.min(), bounds.max());
        }
        if (!call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return null;
        }
        Expression receiver = call.getScope().get();
        String owner = type(receiver);
        if (!owner.isEmpty() && ProjectDeclarations.of(call).find(owner, call).orElse(null) instanceof RecordDeclaration record) {
            Bounds component = record.getParameters().stream().filter(field -> field.getNameAsString().equals(name))
                    .map(field -> LocalTypes.typeName(field.getType())).map(ComparatorArithmetic::smallType)
                    .filter(java.util.Objects::nonNull).findFirst().orElse(null);
            if (component != null) {
                return component;
            }
        }
        if (name.equals("size") && (COLLECTIONS.contains(owner)
                && LibraryTypes.compatible(receiver, owner, "java.util." + owner)
                || Types.isKindOf(receiver, Set.of("Collection", "Map")).orElse(false))) {
            return Bounds.NON_NEGATIVE;
        }
        if (name.equals("length") && TEXT.contains(owner)
                && LibraryTypes.compatible(receiver, owner, "java.lang." + owner)) {
            return Bounds.NON_NEGATIVE;
        }
        if (name.equals("ordinal") && (ProjectDeclarations.of(call).find(owner, call)
                .filter(TypeDeclaration::isEnumDeclaration).isPresent()
                || Types.isKindOf(receiver, Set.of("Enum")).orElse(false))) {
            return Bounds.NON_NEGATIVE;
        }
        return null;
    }

    private static Bounds limited(BinaryExpr binary) {
        Object raw = SearchInput.literal(binary.getRight());
        if (binary.getOperator() == BinaryExpr.Operator.BINARY_AND && !(raw instanceof Long)) {
            raw = SearchInput.literal(binary.getLeft());
        }
        if (!(raw instanceof Long n) || n < Integer.MIN_VALUE || n > Integer.MAX_VALUE) {
            return null;
        }
        return switch (binary.getOperator()) {
            case BINARY_AND -> n >= 0 ? new Bounds(0, n) : null;
            case REMAINDER -> n != 0 ? new Bounds(1 - Math.abs(n), Math.abs(n) - 1) : null;
            case UNSIGNED_RIGHT_SHIFT -> n > 0 && n < 32
                    && Set.of("Integer", "int", "byte", "Byte", "short", "Short", "char", "Character")
                    .contains(type(binary.getLeft()))
                    ? new Bounds(0, Integer.MAX_VALUE >> (n - 1)) : null;
            default -> null;
        };
    }

    private static Bounds smallType(String type) {
        return switch (type) {
            case "Byte", "byte" -> new Bounds(Byte.MIN_VALUE, Byte.MAX_VALUE);
            case "Short", "short" -> new Bounds(Short.MIN_VALUE, Short.MAX_VALUE);
            case "Character", "char" -> new Bounds(Character.MIN_VALUE, Character.MAX_VALUE);
            default -> null;
        };
    }

    private static String type(Expression input) {
        Expression value = Nodes.unwrap(input);
        String resolved = LocalTypes.typeOf(value).orElse("");
        if (!resolved.isEmpty() && !resolved.equals("Object") && !resolved.equals("K") && !resolved.equals("V")) {
            return resolved;
        }
        if (LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter
                && parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda) {
            return ComparatorSites.elementType(lambda);
        }
        RecordDeclaration record = value.findAncestor(RecordDeclaration.class).orElse(null);
        if (record != null && (value.isNameExpr() || value instanceof FieldAccessExpr)) {
            String name = value.isNameExpr() ? value.asNameExpr().getNameAsString() : value.asFieldAccessExpr().getNameAsString();
            return record.getParameters().stream().filter(field -> field.getNameAsString().equals(name))
                    .map(field -> LocalTypes.typeName(field.getType())).findFirst().orElse("");
        }
        return "";
    }
}
