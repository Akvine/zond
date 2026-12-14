package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.BlockStmt;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.temporal.Temporal;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Интерпретируются только известные операции над константами, без вызова кода проекта. */
public final class ConstantOperations {
    private static final Pattern DECIMAL = Pattern.compile("[+-]?[0-9]{1,32}(\\.[0-9]{1,24})?");
    private static final Pattern NUMBER = Pattern.compile("-?[0-9]{1,15}[lL]?");
    private static final Set<String> TYPES = Set.of("BigDecimal", "java.math.BigDecimal");

    private ConstantOperations() {}

    public enum Exact {
        UNKNOWN,
        SAFE,
        ZERO_DIVISOR,
        ROUNDING
    }

    public static Exact exact(MethodCallExpr c) {
        try {
            BigDecimal a = decimal(c.getScope().orElse(null), 6);
            if (a == null) {
                return Exact.UNKNOWN;
            }
            int n = c.getArguments().size();
            boolean exact =
                    n > 0 && c.getArgument(n - 1).toString().matches("(java\\.math\\.)?RoundingMode\\.UNNECESSARY");
            if (c.getNameAsString().equals("setScale") && (n == 1 || n == 2 && exact)) {
                Integer scale = scale(c.getArgument(0));
                if (scale == null) {
                    return Exact.UNKNOWN;
                }
                a.setScale(scale, RoundingMode.UNNECESSARY);
            } else if (c.getNameAsString().equals("divide") && n >= 1 && n <= 3) {
                BigDecimal b = decimal(c.getArgument(0), 6);
                if (b == null) {
                    return Exact.UNKNOWN;
                }
                if (b.signum() == 0) {
                    return Exact.ZERO_DIVISOR;
                }
                if (n == 1) {
                    a.divide(b);
                } else if (n == 2 && exact) {
                    a.divide(b, RoundingMode.UNNECESSARY);
                } else if (n == 3 && exact && scale(c.getArgument(1)) != null) {
                    a.divide(b, scale(c.getArgument(1)), RoundingMode.UNNECESSARY);
                } else {
                    return Exact.UNKNOWN;
                }
            } else {
                return Exact.UNKNOWN;
            }
            return Exact.SAFE;
        } catch (ArithmeticException ex) {
            return Exact.ROUNDING;
        }
    }

    private static Integer scale(Expression e) {
        Long n = integer(e);
        return n != null && n >= -32 && n <= 32 ? n.intValue() : null;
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

    // В аргументах request(long) и проверок границ переполнение int может произойти
    // ещё до расширения выражения до long. Разрядность сохраняется на каждом шаге.
    private record Word(long n, boolean wide) {
        public Word {
            if (!wide) {
                n = (int) n;
            }
        }
    }

    public static Long number(Expression expression) {
        try {
            Word value = word(expression, 8);
            return value == null ? null : value.n;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Word word(Expression expression, int depth) {
        if (depth <= 0) {
            return null;
        }
        Expression e = Nodes.unwrap(expression);
        if (e instanceof IntegerLiteralExpr i) {
            return new Word(i.asNumber().intValue(), false);
        }
        if (e instanceof LongLiteralExpr l) {
            return new Word(l.asNumber().longValue(), true);
        }
        if (e instanceof NameExpr || e instanceof FieldAccessExpr) {
            Expression init = stable(e);
            if (init != null && LocalTypes.findDeclaration(e).orElse(null) instanceof VariableDeclarator v) {
                ConstantOperations.Word value = word(init, depth - 1);
                if (value == null) {
                    return null;
                }
                return switch (v.getTypeAsString()) {
                    case "long", "Long" -> new Word(value.n, true);
                    case "int", "Integer", "short", "byte", "var" -> value;
                    default -> null;
                };
            }
            if (e instanceof FieldAccessExpr field
                    && LocalTypes.findDeclaration(field.getScope()).isEmpty()) {
                return switch (field.toString()) {
                    case "Integer.MIN_VALUE", "java.lang.Integer.MIN_VALUE" -> new Word(Integer.MIN_VALUE, false);
                    case "Integer.MAX_VALUE", "java.lang.Integer.MAX_VALUE" -> new Word(Integer.MAX_VALUE, false);
                    case "Long.MIN_VALUE", "java.lang.Long.MIN_VALUE" -> new Word(Long.MIN_VALUE, true);
                    case "Long.MAX_VALUE", "java.lang.Long.MAX_VALUE" -> new Word(Long.MAX_VALUE, true);
                    default -> null;
                };
            }
        }
        if (e instanceof UnaryExpr u) {
            ConstantOperations.Word x = word(u.getExpression(), depth - 1);
            if (x == null) {
                return null;
            }
            return switch (u.getOperator()) {
                case MINUS -> new Word(-x.n, x.wide);
                case PLUS -> x;
                case BITWISE_COMPLEMENT -> new Word(~x.n, x.wide);
                default -> null;
            };
        }
        if (!(e instanceof BinaryExpr binary)) {
            return null;
        }
        ConstantOperations.Word x = word(binary.getLeft(), depth - 1);
        ConstantOperations.Word y = word(binary.getRight(), depth - 1);
        if (x == null || y == null) {
            return null;
        }
        boolean wide = x.wide || y.wide;
        return switch (binary.getOperator()) {
            case PLUS -> new Word(x.n + y.n, wide);
            case MINUS -> new Word(x.n - y.n, wide);
            case MULTIPLY -> new Word(x.n * y.n, wide);
            case DIVIDE -> y.n == 0 ? null : new Word(x.n / y.n, wide);
            case REMAINDER -> y.n == 0 ? null : new Word(x.n % y.n, wide);
            case LEFT_SHIFT -> new Word(x.wide ? x.n << y.n : (int) x.n << y.n, x.wide);
            case SIGNED_RIGHT_SHIFT -> new Word(x.wide ? x.n >> y.n : (int) x.n >> y.n, x.wide);
            case UNSIGNED_RIGHT_SHIFT -> new Word(x.wide ? x.n >>> y.n : (int) x.n >>> y.n, x.wide);
            default -> null;
        };
    }

    private static BigDecimal decimal(Expression e, int depth) {
        if (e == null || depth == 0) {
            return null;
        }
        if (e instanceof FieldAccessExpr f && TYPES.contains(f.getScope().toString())) {
            return switch (f.getNameAsString()) {
                case "ONE" -> BigDecimal.ONE;
                case "TEN" -> BigDecimal.TEN;
                case "ZERO" -> BigDecimal.ZERO;
                default -> null;
            };
        }
        if (e instanceof ObjectCreationExpr o
                && TYPES.contains(o.getTypeAsString())
                && o.getArguments().size() == 1) {
            if (o.getArgument(0) instanceof StringLiteralExpr s) {
                return DECIMAL.matcher(s.asString()).matches() ? new BigDecimal(s.asString()) : null;
            }
            Long n = integer(o.getArgument(0));
            return n == null ? null : BigDecimal.valueOf(n);
        }
        if (e instanceof MethodCallExpr call) {
            if (TYPES.contains(Evidence.receiver(call))
                    && Evidence.named(call, "valueOf")
                    && call.getArguments().size() == 1
                    && integer(call.getArgument(0)) != null) {
                return BigDecimal.valueOf(integer(call.getArgument(0)));
            }
            if (!Evidence.named(call, "add", "subtract", "multiply")
                    || call.getArguments().size() != 1) {
                return null;
            }
            BigDecimal a = decimal(call.getScope().orElse(null), depth - 1);
            BigDecimal b = decimal(call.getArgument(0), depth - 1);
            if (a == null || b == null || a.precision() + b.precision() > 96) {
                return null;
            }
            return switch (call.getNameAsString()) {
                case "add" -> a.add(b);
                case "subtract" -> a.subtract(b);
                default -> a.multiply(b);
            };
        }
        return decimal(stable(e), depth - 1);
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
