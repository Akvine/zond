package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtBackend.*;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Независимая от Z3 проверка примера из ответа или дискового кеша.
 * Проверяем исходные термы до их преобразования в битовые векторы.
 */
public final class SmtWitness {
    private final Map<Input, Long> variables = new HashMap<>();

    public static boolean verifies(Query query, Proof proof) {
        if (proof.verdict() == Verdict.UNKNOWN || query.domains().size() != proof.example().size()) {
            return false;
        }
        SmtWitness witness = new SmtWitness();
        try {
            for (Map.Entry<Input, IntegralRange> entry : query.domains().entrySet()) {
                Input input = entry.getKey();
                String key = input.name() + (input.kind() == Kind.LENGTH ? ".length" : "");
                String raw = proof.example().get(key);
                if (raw == null) {
                    return false;
                }
                long value = switch (input.kind()) {
                    case NULLNESS -> binaryValue(raw, "null", "не null");
                    case FLAG -> binaryValue(raw, "true", "false");
                    case INT, LENGTH -> Integer.parseInt(raw);
                    case LONG -> Long.parseLong(raw);
                };
                if (input.kind() == Kind.LENGTH && value < 0 || !entry.getValue().contains(value)) {
                    return false;
                }
                witness.variables.put(input, value);
            }
            return witness.satisfies(query.path()) && witness.test(query.goal()) == (proof.verdict() == Verdict.ALWAYS);
        } catch (IllegalArgumentException | ArithmeticException invalidModel) {
            return false;
        }
    }

    public static int binaryValue(String text, String one, String zero) {
        if (one.equals(text)) {
            return 1;
        }
        if (zero.equals(text)) {
            return 0;
        }
        throw new IllegalArgumentException("Значение вне области булевой переменной");
    }

    /**
     * Проверяет конкретный набор входов. Равенства присваиваний помогают подобрать
     * значения временных переменных, но затем проверяются заново вместе со всем путём.
     */
    public Optional<Boolean> evaluate(Query query, Map<Input, Long> candidate) {
        variables.clear();
        variables.putAll(candidate);
        try {
            for (Fact fact : query.path()) {
                if (fact.condition() instanceof Comparison comparison
                        && comparison.op() == com.github.javaparser.ast.expr.BinaryExpr.Operator.EQUALS
                        && comparison.left() instanceof Input input
                        && !(comparison.right() instanceof Input)) {
                    variables.put(input, value(comparison.right()));
                }
            }
            for (Map.Entry<Input, IntegralRange> entry : query.domains().entrySet()) {
                Long number = variables.get(entry.getKey());
                if (number == null || !valid(entry.getKey().kind(), number) || !entry.getValue().contains(number)) {
                    return Optional.empty();
                }
            }
            if (!satisfies(query.path())) {
                return Optional.empty();
            }
            return Optional.of(test(query.goal()));
        } catch (ArithmeticException | IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    private static boolean valid(Kind kind, long value) {
        return switch (kind) {
            case FLAG, NULLNESS -> value == 0 || value == 1;
            case INT -> value == (int) value;
            case LENGTH -> value >= 0 && value <= Integer.MAX_VALUE;
            case LONG -> true;
        };
    }

    public Proof proof(boolean truth) {
        Map<String, String> example = new HashMap<>();
        variables.forEach((input, value) -> {
            String name = input.name() + (input.kind() == Kind.LENGTH ? ".length" : "");
            String text = switch (input.kind()) {
                case FLAG -> value == 1 ? "true" : "false";
                case NULLNESS -> value == 1 ? "null" : "не null";
                default -> value.toString();
            };
            example.put(name, text);
        });
        return new Proof(truth ? Verdict.ALWAYS : Verdict.NEVER, Map.copyOf(example));
    }

    public boolean satisfies(List<Fact> facts) {
        try {
            for (Fact fact : facts) {
                if (!test(fact.condition())) {
                    return false;
                }
            }
            return true;
        } catch (ArithmeticException impossibleBranch) {
            // В альтернативе с делением на ноль нормальное выполнение невозможно.
            return false;
        }
    }

    public boolean test(Condition condition) {
        if (condition instanceof Choice choice) {
            return satisfies(choice.first()) || satisfies(choice.second());
        }
        if (condition instanceof InBounds bounds) {
            long index = value(bounds.index());
            long length = value(bounds.length());
            return index >= 0 && index < length;
        }
        Comparison comparison = (Comparison) condition;
        long left = value(comparison.left());
        long right = value(comparison.right());
        return switch (comparison.op()) {
            case EQUALS -> left == right;
            case NOT_EQUALS -> left != right;
            case LESS -> left < right;
            case LESS_EQUALS -> left <= right;
            case GREATER -> left > right;
            case GREATER_EQUALS -> left >= right;
            default -> throw new IllegalArgumentException(comparison.op().name());
        };
    }

    public long value(Term term) {
        if (term instanceof Input input) {
            if (input.kind() == Kind.LENGTH && Long.valueOf(1).equals(variables.get(new Input(input.name(), Kind.NULLNESS)))) {
                throw new ArithmeticException("Попытка чтения длины null");
            }
            Long result = variables.get(input);
            if (result == null) {
                throw new IllegalArgumentException("Нет значения " + input.name());
            }
            return result;
        }
        if (term instanceof Literal literal) {
            return literal.wide() ? literal.value() : (int) literal.value();
        }
        if (term instanceof Cast cast) {
            long result = value(cast.value());
            return switch (cast.type()) {
                case "byte" -> (byte) result;
                case "char" -> (char) result;
                case "short" -> (short) result;
                case "int" -> (int) result;
                case "long" -> result;
                default -> throw new IllegalArgumentException(cast.type());
            };
        }
        if (term instanceof Select choice) {
            return value(test(choice.test()) ? choice.yes() : choice.no());
        }
        Operation op = (Operation) term;
        return IntegralRange.evaluate(value(op.left()), op.op(), value(op.right()), wide(op));
    }

    public static boolean wide(Term term) {
        if (term instanceof Input input) {
            return input.kind() == Kind.LONG;
        }
        if (term instanceof Literal literal) {
            return literal.wide();
        }
        if (term instanceof Cast cast) {
            return "long".equals(cast.type());
        }
        if (term instanceof Select choice) {
            return wide(choice.yes()) || wide(choice.no());
        }
        Operation op = (Operation) term;
        return switch (op.op()) {
            case LEFT_SHIFT, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT -> wide(op.left());
            default -> wide(op.left()) || wide(op.right());
        };
    }
}
