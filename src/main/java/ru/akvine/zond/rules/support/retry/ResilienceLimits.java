package ru.akvine.zond.rules.support.retry;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.binding.ProfileSettings.Value;
import ru.akvine.zond.rules.support.retry.ResilienceOptions.Setting;

import java.time.Duration;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Проверки правил повторов и изоляции используют один индекс эффективных настроек модуля. */
public final class ResilienceLimits {
    public enum Kind {
        ATTEMPTS, PAUSES, CIRCUIT, BULKHEAD, POOL, RATE, TIME, EVENTS, PROCESSORS, BUDGET
    }

    public record Finding(Value value, String detail) {
    }

    private final Map<Kind, Set<Finding>> findings = new EnumMap<>(Kind.class);

    private ResilienceLimits(ScanContext context) {
        for (ResilienceOptions policy : ResilienceOptions.list(context)) {
            check(policy);
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        ResilienceLimits limits = context.indexes().module(ResilienceLimits.class, () -> new ResilienceLimits(context));
        for (Finding finding : limits.findings.getOrDefault(kind, Set.of())) {
            finding.value().report(scan, finding.detail());
        }
    }

    private void check(ResilienceOptions policy) {
        positive(Kind.EVENTS, policy.setting("eventConsumerBufferSize"));
        switch (policy.component()) {
            case "retry" -> retry(policy);
            case "circuitbreaker" -> circuitBreaker(policy);
            case "bulkhead" -> {
                positive(Kind.BULKHEAD, policy.setting("maxConcurrentCalls"));
                interval(Kind.BULKHEAD, policy.setting("maxWaitDuration"), true);
            }
            case "threadpoolbulkhead" -> pool(policy);
            case "ratelimiter" -> {
                positive(Kind.RATE, policy.setting("limitForPeriod"));
                interval(Kind.RATE, policy.setting("limitRefreshPeriod"), false);
            }
            case "timelimiter" -> interval(Kind.TIME, policy.setting("timeoutDuration"), true);
            default -> {
                // Проверяем только известные компоненты.
            }
        }
    }

    private void retry(ResilienceOptions policy) {
        positive(Kind.ATTEMPTS, policy.setting("maxAttempts"));
        Setting delay = policy.setting("waitDuration");
        interval(Kind.PAUSES, delay, true);
        boolean useDelay = !policy.legacy() || delay.millis() != null && delay.millis() > 0;
        if (useDelay && policy.setting("enableExponentialBackoff").enabled()) {
            Setting growth = policy.setting("exponentialBackoffMultiplier");
            Double factor = growth.decimal();
            if (factor != null && (!Double.isFinite(factor) || factor < 1)) {
                add(Kind.PAUSES, growth.site(), "Для экспоненциальной задержки используйте конечный множитель от 1");
            }
            if (!policy.legacy() || factor != null) {
                interval(Kind.PAUSES, policy.setting("exponentialMaxWaitDuration"), false);
            }
        }
        if (useDelay && policy.setting("enableRandomizedWait").enabled()) {
            Setting random = policy.setting("randomizedWaitFactor");
            Double factor = random.decimal();
            if (factor != null && (!Double.isFinite(factor) || factor < 0 || factor >= 1)) {
                add(Kind.PAUSES, random.site(), "Коэффициент случайного отклонения должен быть от 0 включительно до 1 исключительно");
            }
        }
        RetryBudget budget = RetryBudget.check(policy);
        if (budget != null) {
            add(Kind.BUDGET, budget.site(), "Если обе политики применены к одной операции, TimeLimiter охватывает все попытки. "
                    + "Сумма пауз составляет " + budget.delay() + " мс при лимите " + budget.timeout() + " мс");
        }
    }

    private void circuitBreaker(ResilienceOptions policy) {
        for (String key : List.of("failureRateThreshold", "slowCallRateThreshold")) {
            Setting setting = policy.setting(key);
            Double value = setting.decimal();
            if (value != null && (!Double.isFinite(value) || value <= 0 || value > 100 || policy.legacy() && value < 1)) {
                add(Kind.CIRCUIT, setting.site(), policy.legacy() ? "Укажите процент от 1 до 100"
                        : "Порог должен быть положительным и не больше 100 процентов");
            }
        }
        for (String key : List.of("slidingWindowSize", "minimumNumberOfCalls", "permittedNumberOfCallsInHalfOpenState")) {
            positive(Kind.CIRCUIT, policy.setting(key));
        }
        interval(Kind.CIRCUIT, policy.setting("waitDurationInOpenState"), false);
        interval(Kind.CIRCUIT, policy.setting("slowCallDurationThreshold"), false);
        interval(Kind.CIRCUIT, policy.setting("maxWaitDurationInHalfOpenState"), !policy.legacy());
    }

    private void pool(ResilienceOptions policy) {
        interval(Kind.POOL, policy.setting("keepAliveDuration"), true);
        Setting core = policy.setting("coreThreadPoolSize");
        Setting max = policy.setting("maxThreadPoolSize");
        Long initial = core.integer();
        Long upper = max.integer();
        if (initial == null || upper == null) {
            return;
        }
        if (initial > 0 && upper > 0 && initial > upper) {
            add(Kind.POOL, max.site(), "Максимум " + upper + " меньше основного размера пула " + initial);
        } else if (policy.legacy() && (initial <= 0 && upper > 0 || initial > 1 && upper <= 0)) {
            add(Kind.PROCESSORS, initial <= 0 ? core.site() : max.site(),
                    "Resilience4j 1.7.0 применяет значение по умолчанию из availableProcessors(). "
                            + "Проверьте соотношение размеров пула при лимитах CPU контейнера");
        }
    }

    private void positive(Kind kind, Setting setting) {
        Long count = setting.integer();
        if (count != null && (count < 1 || count > Integer.MAX_VALUE)) {
            add(kind, setting.site(), "Требуется положительное целое число в диапазоне int");
        }
    }

    private void interval(Kind kind, Setting setting, boolean zeroAllowed) {
        Duration duration = setting.duration();
        if (duration != null && (duration.isNegative() || !zeroAllowed && duration.isZero())) {
            add(kind, setting.site(), zeroAllowed ? "Длительность не может быть отрицательной"
                    : "Длительность должна быть положительной");
        }
    }

    private void add(Kind kind, Value site, String detail) {
        findings.computeIfAbsent(kind, key -> new LinkedHashSet<>()).add(new Finding(site, detail));
    }
}
