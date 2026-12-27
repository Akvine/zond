package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.function.Predicate;

/** Неизменяющие проверки длины через локальный предикат, а также совместимые края строки. */
public final class TextPredicates {
    private static final int MAX_OVERLAP = 4096;

    private TextPredicates() {
    }

    public static boolean enough(MethodCallExpr call, boolean truth, Predicate<Expression> subject, long required,
                                 boolean array) {
        if (call.getArguments().isEmpty() || call.getArguments().size() > 5
                || call.getArguments().stream().noneMatch(subject)) {
            return false;
        }
        ClassOrInterfaceDeclaration owner = call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null || call.getScope().filter(scope -> !scope.isThisExpr()
                && !(scope instanceof NameExpr name && name.getNameAsString().equals(owner.getNameAsString())
                && LocalTypes.findDeclaration(scope).isEmpty())).isPresent()) {
            return false;
        }
        MethodDeclaration method = MethodCalls.findCallee(call, owner).orElse(null);
        if (method == null || !(method.isPrivate() || method.isFinal() || method.isStatic() || owner.isFinal()
                || Annotations.has(owner, "UtilityClass") && LibraryTypes.imported(owner,
                "lombok.experimental.UtilityClass", "UtilityClass"))
                || method.getParameters().size() != call.getArguments().size()
                || method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 1
                || !method.getBody().get().getStatement(0).isReturnStmt()) {
            return false;
        }
        Expression test = method.getBody().get().getStatement(0).asReturnStmt().getExpression().orElse(null);
        if (test == null) {
            return false;
        }
        for (int i = 0; i < method.getParameters().size(); i++) {
            Parameter text = method.getParameter(i);
            if (subject.test(call.getArgument(i)) && !ConstantValues.isReassigned(text)
                    && Guards.implies(test, truth, (part, positive) -> proves(part, positive, text, method,
                    call, required, array))) {
                return true;
            }
        }
        return false;
    }

    private static boolean proves(Expression part, boolean truth, Parameter text, MethodDeclaration method,
                                  MethodCallExpr call, long required, boolean array) {
        if (!(part instanceof BinaryExpr comparison)) {
            return false;
        }
        BinaryExpr.Operator operator = truth ? comparison.getOperator() : ShiftBounds.negate(comparison.getOperator());
        Expression other = Nodes.unwrap(comparison.getRight());
        if (!measures(comparison.getLeft(), text, array)) {
            if (!measures(other, text, array)) {
                return false;
            }
            operator = ShiftBounds.reverse(operator);
            other = Nodes.unwrap(comparison.getLeft());
        }
        Node declared = LocalTypes.findDeclaration(other).orElse(null);
        if (declared instanceof Parameter n) {
            int index = method.getParameters().indexOf(n);
            if (index < 0 || ConstantValues.isReassigned(n)) {
                return false;
            }
            other = call.getArgument(index);
        }
        Long limit = ConstantOperations.number(other);
        if (limit == null) {
            return false;
        }
        return switch (operator) {
            case GREATER -> limit >= required - 1;
            case GREATER_EQUALS, EQUALS -> limit >= required;
            case NOT_EQUALS -> required == 1 && limit == 0;
            default -> false;
        };
    }

    private static boolean measures(Expression value, Parameter parameter, boolean array) {
        Expression expression = LocalTypes.initialExpression(value);
        if (array) {
            return expression instanceof FieldAccessExpr size && size.getNameAsString().equals("length")
                    && LocalTypes.findDeclaration(size.getScope()).orElse(null) == parameter;
        }
        return expression instanceof MethodCallExpr size && size.getNameAsString().equals("length")
                && size.getArguments().isEmpty() && size.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == parameter;
    }

    public static boolean withSuffix(NameExpr text, String prefix, long required) {
        return !prefix.isEmpty() && Guards.isProven(text, (condition, truth) ->
                truth && condition instanceof MethodCallExpr call && call.getNameAsString().equals("endsWith")
                        && call.getArguments().size() == 1 && call.getScope().filter(s -> TextValues.same(s, text)).isPresent()
                        && ConstantValues.evaluate(call.getArgument(0)).filter(String.class::isInstance)
                        .map(String.class::cast).filter(suffix -> minimum(prefix, suffix) >= required).isPresent(),
                call -> false);
    }

    /** Наибольшее перекрытие суффикса первого фрагмента с префиксом второго, за линейное время. */
    public static long minimum(String prefix, String suffix) {
        int length = Math.min(prefix.length(), suffix.length());
        if (length == 0 || length > MAX_OVERLAP) {
            return Math.max(prefix.length(), suffix.length());
        }
        int[] borders = new int[length];
        for (int i = 1; i < length; i++) {
            borders[i] = extend(suffix, borders, borders[i - 1], suffix.charAt(i));
        }
        int overlap = 0;
        for (int i = prefix.length() - length; i < prefix.length(); i++) {
            overlap = extend(suffix, borders, overlap, prefix.charAt(i));
        }
        return (long) prefix.length() + suffix.length() - overlap;
    }

    private static int extend(String suffix, int[] borders, int count, char next) {
        while (count > 0 && suffix.charAt(count) != next) {
            count = borders[count - 1];
        }
        return suffix.charAt(count) == next ? count + 1 : count;
    }
}
