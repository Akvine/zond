package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import java.util.Set;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.SpringBeans;

final class ValidationBounds {
    private static final Set<String> VALUE = Set.of("value");
    private static final Set<String> GROUPS = Set.of("groups");
    private static final Set<String> REQUIRED = Set.of("NotNull", "NotEmpty", "NotBlank");

    public static boolean applies(MethodDeclaration method, FlowInterpreter.Host host) {
        if (!method.isPublic()
                || method.isStatic()
                || method.isFinal()
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration bean)
                || !SpringBeans.isBean(bean)
                || !Annotations.has(bean, "Validated")
                || host.hasDirectCaller(method)) {
            return false;
        }
        return Annotations.find(bean, "Validated").stream()
                        .allMatch(a -> AnnotationValues.expressions(a, VALUE).isEmpty())
                && Annotations.find(method, "Validated").stream()
                        .allMatch(a -> AnnotationValues.expressions(a, VALUE).isEmpty());
    }

    public static boolean cascades(
            MethodDeclaration method, Parameter p, FlowInterpreter.Host host, boolean validated) {
        if (!Annotations.has(p, "Valid")
                || Annotations.has(p, "ConvertGroup")
                || Annotations.has(p, "Validated")
                || host.hasDirectCaller(method)) {
            return false;
        }
        if (validated) {
            return true;
        }
        return Annotations.hasAny(p, Set.of("RequestBody", "RequestPart", "ModelAttribute"))
                && Annotations.hasAny(
                        method,
                        Set.of(
                                "RequestMapping",
                                "GetMapping",
                                "PostMapping",
                                "PutMapping",
                                "PatchMapping",
                                "DeleteMapping"))
                && method.getParentNode()
                        .filter(n -> n instanceof ClassOrInterfaceDeclaration t
                                && Annotations.hasAny(t, Set.of("Controller", "RestController"))
                                && !Annotations.has(t, "Validated"))
                        .isPresent()
                && !Annotations.has(method, "Validated")
                && method.getParameters().stream()
                        .noneMatch(a -> Set.of("Errors", "BindingResult").contains(a.getTypeAsString()));
    }

    public static IntegralRange size(Parameter p) {
        long min = 0, max = Integer.MAX_VALUE;
        for (AnnotationExpr a : p.getAnnotations()) {
            if (!AnnotationValues.expressions(a, GROUPS).isEmpty()) {
                continue;
            }
            if (a.getName().getIdentifier().equals("NotEmpty")) {
                min = Math.max(1, min);
            }
            if (!a.getName().getIdentifier().equals("Size")) {
                continue;
            }
            Long lo = bound(a, Set.of("min")), hi = bound(a, Set.of("max"));
            if (lo != null) {
                min = Math.max(min, lo);
            }
            if (hi != null) {
                max = Math.min(max, hi);
            }
        }
        return min <= max && (min > 0 || max < Integer.MAX_VALUE) ? IntegralRange.of(min, max, false) : null;
    }

    public static boolean required(NodeWithAnnotations<?> parameter) {
        return parameter.getAnnotations().stream()
                .anyMatch(a -> REQUIRED.contains(a.getName().getIdentifier())
                        && AnnotationValues.expressions(a, GROUPS).isEmpty());
    }

    public static IntegralRange limit(NodeWithAnnotations<?> parameter, IntegralRange base) {
        long lo = base.min(), hi = base.max();
        for (AnnotationExpr annotation : parameter.getAnnotations()) {
            if (!AnnotationValues.expressions(annotation, GROUPS).isEmpty()) {
                continue;
            }
            String name = annotation.getName().getIdentifier();
            switch (name) {
                case "Positive" -> lo = Math.max(lo, 1);
                case "PositiveOrZero" -> lo = Math.max(lo, 0);
                case "Negative" -> hi = Math.min(hi, -1);
                case "NegativeOrZero" -> hi = Math.min(hi, 0);
                case "Min", "Max" -> {
                    Long value = bound(annotation, VALUE);
                    if (value == null) {
                        continue;
                    }
                    if (name.equals("Min")) {
                        lo = Math.max(lo, value);
                    } else {
                        hi = Math.min(hi, value);
                    }
                }
            }
        }
        return lo <= hi ? IntegralRange.of(lo, hi, base.wide()) : base;
    }

    private static Long bound(AnnotationExpr a, Set<String> attributes) {
        for (Expression expr : AnnotationValues.expressions(a, attributes)) {
            boolean negative = expr instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.MINUS;
            Expression literal = negative ? expr.asUnaryExpr().getExpression() : expr;
            if (!literal.isIntegerLiteralExpr() && !literal.isLongLiteralExpr()) {
                continue;
            }
            try {
                long n = literal.isIntegerLiteralExpr()
                        ? literal.asIntegerLiteralExpr().asNumber().longValue()
                        : literal.asLongLiteralExpr().asNumber().longValue();
                return negative ? Math.negateExact(n) : n;
            } catch (NumberFormatException | ArithmeticException ignored) {
                return null;
            }
        }
        return null;
    }
}
