package ru.akvine.zond.rules.flow;

import java.util.concurrent.TimeUnit;

/** Бюджет одного метода, включая повторные попытки, уточнения и оба исхода условия. */
public final class SmtBudget {
    public enum Priority {
        PATH, RUNTIME_ERROR
    }

    private final SmtOptions options;
    private long remaining;
    private int used;
    private int pressure;

    public SmtBudget(SmtOptions options) {
        this.options = options;
        remaining = options.methodTimeoutMs() == 0 ? Long.MAX_VALUE
                : TimeUnit.MILLISECONDS.toNanos(options.methodTimeoutMs());
    }

    public int used() {
        return used;
    }

    public boolean available() {
        return used < options.maxQueriesPerMethod() && remaining > 0;
    }

    public String reason() {
        return remaining <= 0 ? "Исчерпан бюджет времени SMT для метода" : "Лимит запросов SMT";
    }

    public int allowance(int cost, boolean retry) {
        return allowance(cost, retry, Priority.PATH);
    }

    public int allowance(int cost, boolean retry, Priority priority) {
        if (!available()) {
            return 0;
        }
        long ceiling = options.timeoutMs();
        if (remaining != Long.MAX_VALUE) {
            // Каждый запрос проверяет предикат и его отрицание.
            ceiling = Math.min(ceiling, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining) / 2));
        }
        if (!options.adaptive() || retry || pressure > 0) {
            return (int) ceiling;
        }
        // Проверка реального исключения важнее уточнения обычной развилки. Если общий бюджет
        // близок к исчерпанию, не отдаём его целиком первому сложному условию.
        if (priority == Priority.RUNTIME_ERROR) {
            return (int) ceiling;
        }
        if (remaining != Long.MAX_VALUE) {
            ceiling = Math.min(ceiling, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining) / 4));
        }
        long fraction = cost >= 60 ? 100 : cost >= 20 ? 85 : used > options.maxQueriesPerMethod() * 3L / 4 ? 50 : 65;
        return (int) Math.min(ceiling, Math.max(15L, ceiling * fraction / 100));
    }

    public void completed(long elapsedNanos, boolean interrupted, int allowance) {
        used++;
        long duration = Math.max(elapsedNanos, 0);
        if (remaining != Long.MAX_VALUE) {
            remaining = Math.max(0, remaining - duration);
        }
        if (interrupted || duration >= TimeUnit.MILLISECONDS.toNanos(allowance)) {
            pressure = 2;
        } else if (pressure > 0) {
            pressure--;
        }
    }

    public boolean retry(int allowance) {
        return options.adaptive() && available() && allowance < allowance(0, true)
                && !Thread.currentThread().isInterrupted();
    }
}
