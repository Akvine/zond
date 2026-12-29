package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.rules.support.money.DecimalArithmetic;
import java.time.*;
import java.time.temporal.Temporal;
import java.util.Optional;
import java.util.regex.Pattern;

/** Интерпретируются только известные операции над константами, без вызова кода проекта. */
public final class ConstantOperations {
    private static final Pattern NUMBER = Pattern.compile("-?[0-9]{1,15}[lL]?");

    private ConstantOperations() {}

    public enum Exact {
        UNKNOWN,
        SAFE,
        ZERO_DIVISOR,
        ROUNDING
    }

    public static Exact exact(MethodCallExpr call) {
        return DecimalArithmetic.exact(call);
    }

    private static Long integer(Expression e) {
        String text = e.toString();
        return NUMBER.matcher(text).matches() ? Long.parseLong(text.replaceAll("[lL]$", "")) : null;
    }

    public static Expression stable(Expression e) {
        if (!(e instanceof NameExpr || e instanceof FieldAccessExpr)) {
            return null;
        }
        if (!(LocalTypes.findDeclaration(e).orElse(null) instanceof VariableDeclarator v)) {
            return null;
        }
        if (ConstantValues.isReassigned(v)) {
            return null;
        }
        if (v.getParentNode()
                .filter(n -> n instanceof com.github.javaparser.ast.body.FieldDeclaration f && f.isFinal())
                .isEmpty()) {
            Optional<BlockStmt> block = v.findAncestor(BlockStmt.class);
            if (block.isEmpty()
                    || block.get()
                            .findFirst(
                                    AssignExpr.class,
                                    a -> a.getTarget().toString().equals(v.getNameAsString()))
                            .isPresent()) {
                return null;
            }
        }
        return v.getInitializer().orElse(null);
    }

    /** Цепочка неизменяемых локальных ссылок и полей. */
    public static Expression stableSource(Expression written) {
        Expression current = Nodes.unwrap(written);
        for (int step = 0; step < 8; step++) {
            Expression initial = stable(current);
            if (initial == null) {
                break;
            }
            current = Nodes.unwrap(initial);
        }
        return current;
    }

    public static Long number(Expression expression) {
        if (expression == null) {
            return null;
        }
        return ConstantValues.evaluate(expression).filter(Long.class::isInstance).map(Long.class::cast).orElse(null);
    }

    public static boolean reversed(MethodCallExpr c) {
        try {
            if (Evidence.named(c, "datesUntil") && c.getArguments().size() == 1) {
                Temporal a = time(c.getScope().orElse(null), 6);
                Temporal b = time(c.getArgument(0), 6);
                return a instanceof LocalDate start && b instanceof LocalDate end && start.isAfter(end);
            }
            if (Evidence.named(c, "between")
                    && Evidence.receiver(c).equals("Duration")
                    && c.getArguments().size() == 2
                    && c.getParentNode().orElse(null) instanceof MethodCallExpr use
                    && Evidence.named(use, "timeout")
                    && use.getArguments().contains(c)) {
                Temporal a = time(c.getArgument(0), 6);
                Temporal b = time(c.getArgument(1), 6);
                return a != null
                        && b != null
                        && a.getClass() == b.getClass()
                        && Duration.between(a, b).isNegative()
                        && use.getScope().isPresent()
                        && LocalTypes.findDeclaration(use.getScope().orElseThrow())
                                .filter(v -> v instanceof VariableDeclarator d
                                        && d.getTypeAsString().endsWith("HttpRequest.Builder"))
                                .isPresent();
            }
        } catch (DateTimeException | ArithmeticException ignored) {
            // Некорректный литерал сам по себе ничего не говорит о порядке границ.
        }
        return false;
    }

    private static java.time.temporal.Temporal time(Expression e, int depth) {
        if (depth == 0 || e == null) {
            return null;
        }
        if (!(e instanceof MethodCallExpr call)) {
            return time(stable(e), depth - 1);
        }
        String owner = Evidence.receiver(call);
        if (Evidence.named(call, "of")
                && owner.equals("LocalDate")
                && call.getArguments().size() == 3
                && call.getArguments().stream().allMatch(a -> integer(a) != null)) {
            return LocalDate.of(
                    Math.toIntExact(integer(call.getArgument(0))),
                    Math.toIntExact(integer(call.getArgument(1))),
                    Math.toIntExact(integer(call.getArgument(2))));
        }
        if (call.getArguments().size() != 1) {
            return null;
        }
        Expression arg = call.getArgument(0);
        if (Evidence.named(call, "parse")
                && arg instanceof StringLiteralExpr s
                && s.getValue().length() < 64) {
            return switch (owner) {
                case "LocalDate" -> LocalDate.parse(s.asString());
                case "LocalDateTime" -> LocalDateTime.parse(s.asString());
                case "Instant" -> Instant.parse(s.asString());
                default -> null;
            };
        }
        Long value = integer(arg);
        if (value == null) {
            return null;
        }
        Temporal base = time(call.getScope().orElse(null), depth - 1);
        if (base == null) {
            return null;
        }
        return switch (call.getNameAsString()) {
            case "plusDays" -> base.plus(value, java.time.temporal.ChronoUnit.DAYS);
            case "minusDays" -> base.minus(value, java.time.temporal.ChronoUnit.DAYS);
            case "plusSeconds" -> base.plus(value, java.time.temporal.ChronoUnit.SECONDS);
            case "minusSeconds" -> base.minus(value, java.time.temporal.ChronoUnit.SECONDS);
            default -> null;
        };
    }
}
