package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.SpringBeans;

import java.util.Set;

final class ValidationBounds {
    private static final Set<String> VALUE = Set.of("value");
    private static final Set<String> GROUPS = Set.of("groups");
    private static final Set<String> REQUIRED = Set.of("NotNull", "NotEmpty", "NotBlank");

    static boolean applies(MethodDeclaration method, FlowInterpreter.Host host) {
        if (!method.isPublic() || method.isStatic() || method.isFinal()
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration bean)
                || !SpringBeans.isBean(bean) || !Annotations.has(bean, "Validated")
                || host.hasDirectCaller(method)) return false;
        return Annotations.find(bean, "Validated").stream().allMatch(a -> AnnotationValues.expressions(a, VALUE).isEmpty())
                && Annotations.find(method, "Validated").stream().allMatch(a -> AnnotationValues.expressions(a, VALUE).isEmpty());
    }

    static boolean required(Parameter parameter) {
        return parameter.getAnnotations().stream().anyMatch(a -> REQUIRED.contains(a.getName().getIdentifier())
                && AnnotationValues.expressions(a, GROUPS).isEmpty());
    }

    static IntegralRange limit(Parameter parameter, IntegralRange base) {
        long lo = base.min(), hi = base.max();
        for (AnnotationExpr annotation : parameter.getAnnotations()) {
            if (!AnnotationValues.expressions(annotation, GROUPS).isEmpty()) continue;
            String name = annotation.getName().getIdentifier();
            switch (name) {
                case "Positive" -> lo = Math.max(lo, 1);
                case "PositiveOrZero" -> lo = Math.max(lo, 0);
                case "Negative" -> hi = Math.min(hi, -1);
                case "NegativeOrZero" -> hi = Math.min(hi, 0);
                case "Min", "Max" -> {
                    Long value = bound(annotation);
                    if (value == null) continue;
                    if (name.equals("Min")) lo = Math.max(lo, value);
                    else hi = Math.min(hi, value);
                }
            }
        }
        return lo <= hi ? IntegralRange.of(lo, hi, base.wide()) : base;
    }

    private static Long bound(AnnotationExpr a) {
        for (Expression expr : AnnotationValues.expressions(a, VALUE)) {
            boolean negative = expr instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.MINUS;
            Expression literal = negative ? expr.asUnaryExpr().getExpression() : expr;
            if (!literal.isIntegerLiteralExpr() && !literal.isLongLiteralExpr()) continue;
            try {
                long n = literal.isIntegerLiteralExpr() ? literal.asIntegerLiteralExpr().asNumber().longValue()
                        : literal.asLongLiteralExpr().asNumber().longValue();
                return negative ? Math.negateExact(n) : n;
            } catch (NumberFormatException | ArithmeticException ignored) {
                return null;
            }
        }
        return null;
    }
}
