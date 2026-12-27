package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.rules.support.cql.CqlChecks.Kind;
import ru.akvine.zond.rules.support.cql.CqlChecks.Sink;

/** Пределы литералов проверяются независимо от наличия схемы. */
public final class CqlLimits {
    private static final long MAX_TTL = 630_720_000L;

    private CqlLimits() {
    }

    public static void limit(CqlTokens tokens, Sink sink) {
        for (int i = tokens.find(1, "limit"); i >= 0; i = tokens.find(i + 1, "limit")) {
            CqlTokens value = tokens.after(i);
            if (outside(value, 1, Integer.MAX_VALUE)) {
                sink.report(Kind.LIMIT, "LIMIT и PER PARTITION LIMIT в CQL требуют положительное число типа int.");
                return;
            }
        }
    }

    public static void ttl(CqlTokens value, boolean counter, boolean table, Sink sink) {
        if (outside(value, 0, MAX_TTL)) {
            sink.report(Kind.TTL, "TTL в Cassandra задаётся целым числом секунд от 0 до 630720000.");
        } else if (counter && (!table || !Long.valueOf(0).equals(value.integer()))) {
            sink.report(Kind.COUNTER_OPTIONS, "Для счётчиков нельзя задавать время жизни.");
        }
    }

    private static boolean outside(CqlTokens value, int min, long max) {
        if (value.binding() || value.size() == 0) {
            return false;
        }
        Long number = value.integer();
        return number == null || number < min || number > max;
    }
}
