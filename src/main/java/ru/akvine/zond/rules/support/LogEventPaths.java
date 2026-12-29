package ru.akvine.zond.rules.support;

import ru.akvine.zond.rules.support.BranchConditions.Path;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Собирает разные последовательности действий, не смешивая параметры из взаимоисключающих веток. */
public final class LogEventPaths {
    private static final int MAX_FLAGS = 5;
    private final List<Operation> operations = new ArrayList<>();
    private int mask;

    public record Operation(LogEvent.Step step, List<Path> paths) {
    }

    public boolean full() {
        return operations.size() >= LogEvent.LIMIT;
    }

    public void add(LogEvent.Step step, List<Path> paths) {
        if (!paths.isEmpty()) {
            mask |= LogConditions.bits(paths);
            operations.add(new Operation(step, paths));
        }
    }

    public LogEvent build(boolean enabled, boolean uncertain, List<Path> terminal) {
        mask |= LogConditions.bits(terminal);
        if (terminal.isEmpty()) {
            return null;
        }
        if (mask == 0) {
            return new LogEvent(enabled, operations.stream().map(Operation::step).toList(), uncertain);
        }
        Set<Long> unique = new HashSet<>();
        List<List<LogEvent.Step>> variants = new ArrayList<>();
        if (Integer.bitCount(mask) > MAX_FLAGS) {
            // При превышении бюджета рассматриваем по одному подходящему состоянию на действие.
            uncertain = true;
            for (Path end : terminal) {
                include(end.positive(), unique, variants);
                for (Operation operation : operations) {
                    for (Path path : operation.paths()) {
                        Path combined = end.merge(path);
                        if (combined != null) {
                            include(combined.positive(), unique, variants);
                            break;
                        }
                    }
                }
            }
        } else {
            for (int state = mask; ; state = (state - 1) & mask) {
                if (LogConditions.matches(terminal, state)) {
                    include(state, unique, variants);
                }
                if (state == 0) {
                    break;
                }
            }
        }
        return variants.isEmpty() ? null : new LogEvent(enabled, variants.getFirst(), uncertain,
                variants.size() == 1 ? List.of() : List.copyOf(variants));
    }

    public void include(int state, Set<Long> unique, List<List<LogEvent.Step>> variants) {
        if (variants.size() >= 1 << MAX_FLAGS) {
            return;
        }
        long selected = 0;
        for (int index = 0; index < operations.size(); index++) {
            if (LogConditions.matches(operations.get(index).paths(), state)) {
                selected |= 1L << index;
            }
        }
        if (unique.add(selected)) {
            List<LogEvent.Step> steps = new ArrayList<>(Long.bitCount(selected));
            for (int index = 0; index < operations.size(); index++) {
                if ((selected & (1L << index)) != 0) {
                    steps.add(operations.get(index).step());
                }
            }
            variants.add(List.copyOf(steps));
        }
    }
}
