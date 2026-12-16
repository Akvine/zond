package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;

/**
 * Ограниченные сведения о связи двух значений в одной точке исполнения.
 * Отношение задаётся множеством возможных исходов сравнения. Неизвестны все три исхода.
 */
final class PathFacts {
    private static final int LT = 1;
    private static final int EQ = 2;
    private static final int GT = 4;
    private static final int ANY = LT | EQ | GT;
    private static final int MAX_PAIRS = 32;
    private static final int MAX_CHOICES = 32;

    private record Pair(String left, String right) {
        public boolean mentions(String name) {
            return depends(left, name) || depends(right, name);
        }

        private static boolean depends(String key, String name) {
            return key.equals(name) || key.equals(name + ".length");
        }
    }

    private sealed interface Guard {
        public boolean mentions(String name);
    }

    private record ByValue(String selector, IntegralRange range) implements Guard {
        @Override
        public boolean mentions(String name) {
            return selector.equals(name);
        }
    }

    private record ByComparison(Pair pair, int mask) implements Guard {
        @Override
        public boolean mentions(String name) {
            return pair.mentions(name);
        }
    }

    private record Choice(Guard guard, String target, FlowValue result) {}

    private record Test(String flag, boolean truth, Pair pair, int mask) {}

    private final Map<Pair, Integer> relations = new HashMap<>();
    private final List<Choice> choices = new ArrayList<>();
    private final List<Test> tests = new ArrayList<>();

    public void adopt(PathFacts source) {
        relations.clear();
        relations.putAll(source.relations);
        choices.clear();
        choices.addAll(source.choices);
        tests.clear();
        tests.addAll(source.tests);
    }

    public void forget(String name) {
        relations.keySet().removeIf(pair -> pair.mentions(name));
        choices.removeIf(c -> c.guard.mentions(name) || c.target.equals(name));
        tests.removeIf(test -> test.flag.equals(name) || test.pair.mentions(name));
    }

    public void copyFlag(String source, String destination) {
        int testCount = tests.size();
        for (int i = 0; i < testCount && tests.size() < MAX_CHOICES; i++) {
            Test test = tests.get(i);
            if (test.flag.equals(source) && !test.pair.mentions(destination)) {
                tests.add(new Test(destination, test.truth, test.pair, test.mask));
            }
        }
        int choiceCount = choices.size();
        for (int i = 0; i < choiceCount && choices.size() < MAX_CHOICES; i++) {
            Choice choice = choices.get(i);
            if (choice.guard instanceof ByValue condition && source.equals(condition.selector)) {
                remember(destination, condition.range, choice.target, choice.result);
            }
        }
    }

    private static int mask(Operator op) {
        return switch (op) {
            case LESS -> LT;
            case LESS_EQUALS -> LT | EQ;
            case GREATER -> GT;
            case GREATER_EQUALS -> GT | EQ;
            case EQUALS -> EQ;
            case NOT_EQUALS -> LT | GT;
            default -> ANY;
        };
    }

    private static int reverse(int value) {
        return (value & LT) << 2 | (value & EQ) | (value & GT) >> 2;
    }

    private int direct(String left, String right) {
        if (left.equals(right)) {
            return EQ;
        }
        return relations.getOrDefault(new Pair(left, right), ANY);
    }

    // Если a < b и b <= c, то a < c. Не храним матрицу для всех локальных переменных.
    private int outcomes(String left, String right) {
        int result = direct(left, right);
        for (Entry<PathFacts.Pair, Integer> entry : relations.entrySet()) {
            Pair pair = entry.getKey();
            if (!pair.left.equals(left) || pair.right.equals(right)) {
                continue;
            }
            int a = entry.getValue();
            int b = direct(pair.right, right);
            if (b == ANY) {
                continue;
            }
            if (a == EQ) {
                result &= b;
            } else if (b == EQ) {
                result &= a;
            } else if (((a | b) & GT) == 0) {
                result &= (a & b & EQ) | LT;
            } else if (((a | b) & LT) == 0) {
                result &= (a & b & EQ) | GT;
            }
        }
        return result;
    }

    public Operator comparison(String left, String right) {
        return operator(outcomes(left, right));
    }

    private static Operator operator(int mask) {
        return switch (mask) {
            case LT -> Operator.LESS;
            case LT | EQ -> Operator.LESS_EQUALS;
            case GT -> Operator.GREATER;
            case GT | EQ -> Operator.GREATER_EQUALS;
            case EQ -> Operator.EQUALS;
            case LT | GT -> Operator.NOT_EQUALS;
            default -> null;
        };
    }

    public boolean allows(String left, Operator op, String right) {
        return left == null || right == null || (outcomes(left, right) & mask(op)) != 0;
    }

    public void assume(String left, Operator op, String right) {
        if (left == null || right == null || left.equals(right)) {
            return;
        }
        constrain(left, mask(op), right);
    }

    private void constrain(String left, int mask, String right) {
        if (relations.size() >= MAX_PAIRS * 2 && !relations.containsKey(new Pair(left, right))) {
            return;
        }
        int possible = outcomes(left, right) & mask;
        if (possible == ANY || possible == 0) {
            return;
        }
        relations.put(new Pair(left, right), possible);
        relations.put(new Pair(right, left), reverse(possible));
    }

    public void join(PathFacts a, PathFacts b, Map<String, FlowValue> first, Map<String, FlowValue> second) {
        a.relations.forEach((key, mask) -> {
            int merged = mask | b.relations.getOrDefault(key, ANY);
            if (merged != ANY) {
                relations.put(key, merged);
            }
        });
        preserve(a, b, second);
        preserve(b, a, first);
        for (Test test : a.tests) {
            if (b.tests.contains(test)) {
                tests.add(test);
            }
        }
        distinguish(first, second, a, b);
    }

    // Условие, установленное первыми case, остаётся в силе при добавлении следующего case,
    // если в нём это условие невозможно. Иначе оно должно быть верно на обоих путях.
    private void preserve(PathFacts source, PathFacts other, Map<String, FlowValue> values) {
        for (Choice choice : source.choices) {
            if (choices.size() >= MAX_CHOICES) {
                return;
            }
            boolean impossible =
                    switch (choice.guard) {
                        case ByValue check -> {
                            FlowValue value = values.get(check.selector);
                            yield value != null
                                    && value.numeric()
                                    && !value.range().overlaps(check.range);
                        }
                        case ByComparison check -> (other.outcomes(check.pair.left, check.pair.right) & check.mask)
                                == 0;
                    };
            if ((impossible || other.choices.contains(choice)) && !choices.contains(choice)) {
                choices.add(choice);
            }
        }
    }

    // Условие осталось во флаге, например boolean outside = i >= data.length.
    public void rememberTests(String flag, boolean truth, PathFacts branch) {
        for (Entry<PathFacts.Pair, Integer> entry : branch.relations.entrySet()) {
            if (tests.size() >= MAX_CHOICES) {
                return;
            }
            Pair pair = entry.getKey();
            if (pair.left.compareTo(pair.right) >= 0
                    || pair.mentions(flag)
                    || entry.getValue().equals(relations.get(pair))) {
                continue;
            }
            Test test = new Test(flag, truth, pair, entry.getValue());
            if (!tests.contains(test)) {
                tests.add(test);
            }
        }
    }

    // Уточнение границ по обе стороны сохранённых сравнений. Двух проходов достаточно
    // для цепочки x < y < z при любом порядке обхода. Более длинные цепочки могут потерять точность.
    public boolean propagate(Map<String, FlowValue> values) {
        for (int pass = 0; pass < 2; pass++) {
            boolean changed = false;
            for (Test test : tests) {
                FlowValue flag = values.get(test.flag);
                if (flag != null && flag.isConstant(test.truth ? 1 : 0)) {
                    if ((outcomes(test.pair.left, test.pair.right) & test.mask) == 0) {
                        return false;
                    }
                    constrain(test.pair.left, test.mask, test.pair.right);
                }
            }
            for (Entry<PathFacts.Pair, Integer> entry : relations.entrySet()) {
                Pair pair = entry.getKey();
                FlowValue a = values.get(pair.left);
                FlowValue b = values.get(pair.right);
                if (a == null || b == null || !a.numeric() || !b.numeric()) {
                    continue;
                }
                Operator op = operator(entry.getValue());
                if (op == null) {
                    continue;
                }
                IntegralRange narrowed = a.range().restrict(op, b.range());
                if (narrowed == null) {
                    return false;
                }
                if (!narrowed.equals(a.range())) {
                    values.put(pair.left, a.withRange(narrowed));
                    changed = true;
                }
            }
            for (Choice choice : choices) {
                FlowValue current = values.get(choice.target);
                if (current == null || !matches(choice.guard, values)) {
                    continue;
                }
                FlowValue result = choice.result;
                if (current.numeric() && result.numeric()) {
                    IntegralRange overlap = current.range().intersect(result.range());
                    if (overlap == null) {
                        return false;
                    }
                    if (!overlap.equals(current.range())) {
                        values.put(choice.target, current.withRange(overlap));
                        changed = true;
                    }
                } else if (current.isNullish() && !current.isNull() && (result.isNull() || result.isNotNull())) {
                    values.put(choice.target, result);
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
        }
        return true;
    }

    // На каждом пути селектор имеет своё непересекающееся множество значений.
    // Это позволяет восстановить значение другой переменной после слияния веток.
    private void distinguish(
            Map<String, FlowValue> first, Map<String, FlowValue> second, PathFacts left, PathFacts right) {
        if (choices.size() >= MAX_CHOICES) {
            return;
        }
        List<String> differences = new ArrayList<>();
        first.forEach((name, value) -> {
            FlowValue other = second.get(name);
            if (other != null
                    && !name.startsWith("this.")
                    && (value.nullness() != other.nullness() || !Objects.equals(value.range(), other.range()))) {
                differences.add(name);
            }
        });
        if (differences.isEmpty()) {
            return;
        }
        // Повторная проверка x < y (включая запись y > x) выбирает ту же ветку.
        for (Entry<PathFacts.Pair, Integer> entry : left.relations.entrySet()) {
            Pair pair = entry.getKey();
            int a = entry.getValue();
            int b = right.relations.getOrDefault(pair, ANY);
            if (pair.left.compareTo(pair.right) >= 0 || (a & b) != 0) {
                continue;
            }
            for (String target : differences) {
                if (choices.size() >= MAX_CHOICES) {
                    return;
                }
                remember(new ByComparison(pair, a), target, first.get(target));
                remember(new ByComparison(pair, b), target, second.get(target));
            }
        }
        if (differences.size() < 2) {
            return;
        }
        for (String selector : differences) {
            FlowValue a = first.get(selector);
            FlowValue b = second.get(selector);
            if (!a.numeric() || !b.numeric() || a.range().overlaps(b.range())) {
                continue;
            }
            for (String target : differences) {
                if (choices.size() >= MAX_CHOICES) {
                    return;
                }
                if (!target.equals(selector)) {
                    remember(selector, a.range(), target, first.get(target));
                    remember(selector, b.range(), target, second.get(target));
                }
            }
        }
    }

    public void remember(String selector, IntegralRange guard, String target, FlowValue result) {
        remember(new ByValue(selector, guard), target, result);
    }

    private void remember(Guard guard, String target, FlowValue result) {
        if (guard.mentions(target) || choices.size() >= MAX_CHOICES) {
            return;
        }
        Choice choice = new Choice(guard, target, result);
        if (!choices.contains(choice)) {
            choices.add(choice);
        }
    }

    private boolean matches(Guard guard, Map<String, FlowValue> values) {
        return switch (guard) {
            case ByValue check -> {
                FlowValue value = values.get(check.selector);
                yield value != null
                        && value.numeric()
                        && value.range().equals(value.range().intersect(check.range));
            }
            case ByComparison check -> (outcomes(check.pair.left, check.pair.right) & ~check.mask) == 0;
        };
    }

    public boolean sameAs(PathFacts other) {
        return relations.equals(other.relations) && choices.equals(other.choices) && tests.equals(other.tests);
    }
}
