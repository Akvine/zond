package ru.akvine.zond.rules.flow;

import org.springframework.core.env.Environment;

/** Настройки передаются вместе со сканированием, без глобального состояния решателя. */
public record SmtOptions(boolean enabled, int timeoutMs, int maxQueriesPerMethod,
                         boolean cache, boolean incremental, boolean counterexamples) {
    public static final SmtOptions DEFAULT = new SmtOptions(true, 100, 30, true, true, true);

    public SmtOptions {
        if (timeoutMs < 1) {
            throw new IllegalArgumentException("zond.smt.timeout-ms должен быть положительным");
        }
        if (maxQueriesPerMethod < 0) {
            throw new IllegalArgumentException(
                    "zond.smt.max-queries-per-method не может быть отрицательным");
        }
    }

    public static SmtOptions from(Environment env) {
        return new SmtOptions(
                env.getProperty("zond.smt.enabled", Boolean.class, DEFAULT.enabled),
                env.getProperty("zond.smt.timeout-ms", Integer.class, DEFAULT.timeoutMs),
                env.getProperty("zond.smt.max-queries-per-method", Integer.class, DEFAULT.maxQueriesPerMethod),
                env.getProperty("zond.smt.cache.enabled", Boolean.class, DEFAULT.cache),
                env.getProperty("zond.smt.incremental", Boolean.class, DEFAULT.incremental),
                env.getProperty("zond.smt.counterexamples", Boolean.class, DEFAULT.counterexamples));
    }
}
