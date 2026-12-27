package ru.akvine.zond.rules.support.retry;

import ru.akvine.zond.rules.support.binding.ProfileSettings.Value;
import ru.akvine.zond.rules.support.retry.ResilienceOptions.Setting;

import java.math.BigInteger;

/** Суммирует промежутки между попытками. Таймаут отдельной попытки сюда не относится. */
public record RetryBudget(Value site, BigInteger delay, long timeout) {
    private static final int MAX_STEPS = 1024;

    public static RetryBudget check(ResilienceOptions policy) {
        if (!policy.scope().equals("instances") || !outside(policy)) {
            return null;
        }
        ResilienceOptions timer = policy.sibling("timelimiter");
        Setting count = policy.setting("maxAttempts");
        Setting pause = policy.setting("waitDuration");
        Setting limit = timer.setting("timeoutDuration");
        Long attempts = count.integer();
        Long timeout = limit.millis();
        Long delay = pause.millis();
        if (attempts == null || attempts <= 1 || attempts > Integer.MAX_VALUE || timeout == null || timeout <= 0
                || policy.setting("intervalBiFunction").site() != null || policy.setting("intervalFunction").site() != null) {
            return null;
        }
        boolean implicit = policy.legacy() && (pause.site() == null || Long.valueOf(0).equals(delay));
        if (implicit) {
            delay = 500L;
        }
        if (delay == null || delay <= 0) {
            return null;
        }
        BigInteger waits = total(policy, attempts - 1, delay, implicit);
        if (waits == null || waits.compareTo(BigInteger.valueOf(timeout)) <= 0) {
            return null;
        }
        Value site = policy.explicit(count) ? count.site() : policy.explicit(pause) ? pause.site()
                : policy.explicit(limit) ? limit.site() : count.site();
        return new RetryBudget(site, waits, timeout);
    }

    private static boolean outside(ResilienceOptions policy) {
        Setting retry = policy.global("resilience4j.retry.retry-aspect-order");
        Setting timer = policy.global("resilience4j.timelimiter.time-limiter-aspect-order");
        Long outer = timer.integer();
        Long inner = retry.integer();
        if (policy.legacy() && retry.site() == null) {
            inner = Integer.MAX_VALUE - 4L;
        }
        if (policy.legacy() && timer.site() == null) {
            outer = Integer.MAX_VALUE - 1L;
        }
        return outer != null && inner != null && outer >= Integer.MIN_VALUE && inner <= Integer.MAX_VALUE && outer < inner;
    }

    private static BigInteger total(ResilienceOptions policy, long intervals, long delay, boolean implicit) {
        Setting exponential = policy.setting("enableExponentialBackoff");
        Setting random = policy.setting("enableRandomizedWait");
        if (!implicit && (random.enabled() || uncertain(random) || uncertain(exponential))) {
            return null;
        }
        if (implicit || !exponential.enabled()) {
            return BigInteger.valueOf(delay).multiply(BigInteger.valueOf(intervals));
        }
        Setting growth = policy.setting("exponentialBackoffMultiplier");
        Setting cap = policy.setting("exponentialMaxWaitDuration");
        Double factor = growth.decimal();
        Long maximum = cap.millis();
        if (policy.legacy() && growth.site() == null) {
            factor = 1.5;
            maximum = Long.MAX_VALUE;
        }
        if (cap.site() == null) {
            maximum = Long.MAX_VALUE;
        }
        if (factor == null || !Double.isFinite(factor) || factor < 1 || maximum == null || maximum <= 0) {
            return null;
        }
        BigInteger sum = BigInteger.ZERO;
        long current = Math.min(maximum, delay);
        for (long step = 0; step < intervals && step < MAX_STEPS; step++) {
            long next = Math.min(maximum, (long) (current * factor));
            if (next == current) {
                return sum.add(BigInteger.valueOf(current).multiply(BigInteger.valueOf(intervals - step)));
            }
            sum = sum.add(BigInteger.valueOf(current));
            current = next;
        }
        return intervals <= MAX_STEPS ? sum : null;
    }

    private static boolean uncertain(Setting flag) {
        return flag.site() != null && !flag.enabled() && !"false".equalsIgnoreCase(flag.text());
    }
}
