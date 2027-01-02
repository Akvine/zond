package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtBackend.*;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Два воспроизводимых примера с разными результатами исключают постоянное условие.
 * Если найден только один, для доказательства нужен независимый вывод из ограничений
 * пути. В остальных случаях передаём исходный запрос решателю без изменений.
 */
public final class SmtExamples {
    private static final int MAX_ATTEMPTS = 96;
    private static final List<Long> SEEDS = List.of(0L, 1L, 2L, -1L, 3L);

    private final Query query;
    private final SmtWitness witness = new SmtWitness();
    private final Map<Input, Long> values = new HashMap<>();
    private boolean accepted;
    private boolean rejected;
    private int attempts;

    public SmtExamples(Query query) {
        this.query = query;
    }

    public Optional<Proof> classify() {
        attempts = 0;
        accepted = false;
        rejected = false;
        List<Input> inputs = new ArrayList<>(query.domains().keySet());
        inputs.sort(Comparator.comparing(Input::name).thenComparing(Input::kind));
        Set<Long> candidates = new LinkedHashSet<>(SEEDS);
        boundaries(query.goal(), candidates);
        for (Fact fact : query.path()) {
            boundaries(fact.condition(), candidates);
        }
        // Сначала меняем все входы вместе, затем по одному на фоне обычных значений.
        for (long seed : candidates) {
            fill(inputs, seed);
            Optional<Proof> result = tryCurrent();
            if (result.isPresent()) {
                return result;
            }
        }
        // Для x % a и x % b проверяем также следующий период. Каждый пример заново
        // проходит все условия, включая знаковую арифметику и переполнение Java.
        Optional<Proof> periodic = tryPeriods(inputs, candidates);
        if (periodic.isPresent()) {
            return periodic;
        }
        // Крайние размеры, например длина массива из нескольких полных блоков.
        candidates.add(Long.MAX_VALUE);
        candidates.add(Long.MIN_VALUE);
        for (long seed : SEEDS) {
            fill(inputs, seed);
            for (Input input : inputs) {
                IntegralRange range = query.domains().get(input);
                long original = values.get(input);
                for (long choice : candidates) {
                    if (attempts >= MAX_ATTEMPTS) {
                        return Optional.empty();
                    }
                    long value = fit(range, choice);
                    if (value != original) {
                        values.put(input, value);
                        Optional<Proof> result = tryCurrent();
                        if (result.isPresent()) {
                            return result;
                        }
                    }
                }
                values.put(input, original);
            }
        }
        return Optional.empty();
    }

    public Optional<Proof> tryPeriods(List<Input> inputs, Set<Long> candidates) {
        Set<Long> steps = new LinkedHashSet<>();
        for (Fact fact : query.path()) {
            if (!(fact.condition() instanceof Comparison test)) {
                continue;
            }
            Term term = test.right() instanceof Cast cast ? cast.value() : test.right();
            if (term instanceof Operation operation && operation.op() == com.github.javaparser.ast.expr.BinaryExpr.Operator.REMAINDER
                    && operation.left() instanceof Input && operation.right() instanceof Literal divisor
                    && divisor.value() != Long.MIN_VALUE && Math.abs(divisor.value()) > 1) {
                steps.add(Math.abs(divisor.value()));
            }
        }
        if (steps.isEmpty()) {
            return Optional.empty();
        }
        int limit = Math.min(MAX_ATTEMPTS, attempts + 32);
        for (long step : steps) {
            for (long seed : candidates) {
                if (attempts >= limit) {
                    return Optional.empty();
                }
                long shifted = seed < 0 ? seed - step : seed + step;
                if (candidates.contains(shifted)) {
                    continue;
                }
                fill(inputs, shifted);
                Optional<Proof> result = tryCurrent();
                if (result.isPresent()) {
                    return result;
                }
            }
        }
        return Optional.empty();
    }

    private Optional<Proof> tryCurrent() {
        if (attempts++ >= MAX_ATTEMPTS) {
            return Optional.empty();
        }
        Optional<Boolean> result = witness.evaluate(query, values);
        if (result.isEmpty()) {
            return Optional.empty();
        }
        boolean truth = result.get();
        if (accepted && !truth || rejected && truth) {
            return Optional.of(Proof.UNKNOWN);
        }
        if (!accepted && !rejected && SmtImplications.implies(query, truth)) {
            Proof proof = witness.proof(truth);
            if (SmtWitness.verifies(query, proof)) {
                return Optional.of(proof);
            }
        }
        accepted |= truth;
        rejected |= !truth;
        return Optional.empty();
    }

    private void fill(List<Input> inputs, long seed) {
        for (Input input : inputs) {
            values.put(input, fit(query.domains().get(input), seed));
        }
    }

    private static long fit(IntegralRange range, long seed) {
        for (IntegralRange.Span span : range.spans()) {
            if (seed <= span.high()) {
                return Math.max(span.low(), seed);
            }
        }
        return range.max();
    }

    private static void boundaries(Condition condition, Set<Long> candidates) {
        if (condition instanceof Comparison comparison) {
            addLiteral(comparison.left(), candidates);
            addLiteral(comparison.right(), candidates);
        } else if (condition instanceof Choice choice) {
            for (Fact fact : choice.first()) {
                boundaries(fact.condition(), candidates);
            }
            for (Fact fact : choice.second()) {
                boundaries(fact.condition(), candidates);
            }
        } else if (condition instanceof InBounds bounds) {
            addLiteral(bounds.index(), candidates);
        }
    }

    private static void addLiteral(Term term, Set<Long> candidates) {
        if (candidates.size() >= 24) {
            return;
        }
        if (term instanceof Cast cast) {
            addLiteral(cast.value(), candidates);
        } else if (term instanceof Operation operation) {
            addLiteral(operation.left(), candidates);
            addLiteral(operation.right(), candidates);
        } else if (term instanceof Literal literal) {
            long value = literal.value();
            candidates.add(value);
            if (value > Long.MIN_VALUE) {
                candidates.add(value - 1);
            }
            if (value < Long.MAX_VALUE) {
                candidates.add(value + 1);
            }
        }
    }
}
