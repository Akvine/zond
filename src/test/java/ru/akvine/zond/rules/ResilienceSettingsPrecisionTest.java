package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ImplicitBulkheadCapacityRule;
import ru.akvine.zond.rules.logical.InvalidBulkheadRule;
import ru.akvine.zond.rules.logical.InvalidCircuitBreakerRule;
import ru.akvine.zond.rules.logical.InvalidEventBufferRule;
import ru.akvine.zond.rules.logical.InvalidRateLimiterRule;
import ru.akvine.zond.rules.logical.InvalidRetryAttemptsRule;
import ru.akvine.zond.rules.logical.InvalidRetryDelayRule;
import ru.akvine.zond.rules.logical.InvalidThreadPoolBulkheadRule;
import ru.akvine.zond.rules.logical.NegativeTimeLimiterTimeoutRule;
import ru.akvine.zond.rules.resources.RetryBudgetExceededRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;
import static ru.akvine.zond.rules.EnterpriseSamples.verify;

public class ResilienceSettingsPrecisionTest {
    private static final String CONFIG = "@@application.properties\n";
    private static final String BUILD = """
            @@build.gradle
            plugins { id 'java' }
            dependencies { implementation 'io.github.resilience4j:resilience4j-spring-boot2:1.7.0' }
            """;
    private static final String ORDER = """
            resilience4j.retry.retry-aspect-order=20
            resilience4j.timelimiter.time-limiter-aspect-order=10
            """;

    @Test
    public void separatesTheBudgetOfEachAttemptFromTheBudgetOfTheWholeSeries() {
        String operations = """
                resilience4j.retry.instances.orders.max-attempts=3
                resilience4j.retry.instances.orders.wait-duration=2s
                resilience4j.timelimiter.instances.orders.timeout-duration=3s
                """;
        RetryBudgetExceededRule rule = new RetryBudgetExceededRule();
        assertThat(rule.checkContext(sample(CONFIG + operations))).isEmpty();
        assertThat(rule.checkContext(sample(BUILD + CONFIG + operations))).isEmpty();
        verify(rule, CONFIG + ORDER + operations, CONFIG + ORDER.replace("=10", "=30") + operations);
        verify(rule, CONFIG + ORDER + operations, CONFIG + ORDER + operations.replace("3s", "4s"));
    }

    @Test
    public void computesCappedExponentialPausesAndSkipsUnknownTiming() {
        RetryBudgetExceededRule rule = new RetryBudgetExceededRule();
        String code = CONFIG + ORDER + """
                resilience4j.retry.instances.booking.maxAttempts=4
                resilience4j.retry.instances.booking.waitDuration=PT1S
                resilience4j.retry.instances.booking.enableExponentialBackoff=true
                resilience4j.retry.instances.booking.exponentialBackoffMultiplier=3
                resilience4j.retry.instances.booking.exponentialMaxWaitDuration=2s
                resilience4j.timelimiter.instances.booking.timeout-duration=4900ms
                """;
        assertThat(rule.checkContext(sample(code))).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("5000", "4900"));
        assertThat(rule.checkContext(sample(code.replace("4900ms", "5s")))).isEmpty();
        assertThat(rule.checkContext(sample(code + "resilience4j.retry.instances.booking.enable-randomized-wait=true"))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("=3\n", "=${FACTOR}\n")))).isEmpty();
    }

    @Test
    public void readsBaseConfigurationButKeepsIndependentProfilesIsolated() {
        String common = CONFIG + ORDER + """
                resilience4j.retry.configs.store.wait-duration=1s
                resilience4j.retry.configs.store.max-attempts=4
                resilience4j.retry.instances.orders.base-config=store
                """;
        String prod = """
                @@application-prod.properties
                resilience4j.timelimiter.instances.orders.timeout-duration=2s
                """;
        RetryBudgetExceededRule rule = new RetryBudgetExceededRule();
        verify(rule, common + prod, common.replace("@@application.properties", "@@application-green.properties") + prod);
        verify(rule, common + prod, common + prod.replace("prod", "test"));
        verify(rule, common + prod, common + prod + "resilience4j.retry.instances.orders.max-attempts=1\n");
    }

    @Test
    public void honorsVersionSpecificZeroDelayAndPoolDefaults() {
        String code = CONFIG + ORDER + """
                resilience4j.retry.instances.orders.maxAttempts=4
                resilience4j.retry.instances.orders.waitDuration=0ms
                resilience4j.timelimiter.instances.orders.timeoutDuration=1200ms
                """;
        verify(new RetryBudgetExceededRule(), BUILD + code, code);
        String pool = CONFIG + """
                resilience4j.thread-pool-bulkhead.instances.client.max-thread-pool-size=4
                resilience4j.thread-pool-bulkhead.instances.client.core-thread-pool-size=0
                """;
        ImplicitBulkheadCapacityRule rule = new ImplicitBulkheadCapacityRule();
        verify(rule, BUILD + pool, pool);
        assertThat(rule.checkContext(sample(BUILD + pool))).extracting(Violation::confidence)
                .containsExactly(Confidence.SUSPICION);
        assertThat(new InvalidThreadPoolBulkheadRule().checkContext(sample(BUILD + pool))).isEmpty();
    }

    @Test
    public void considersOnlyEnabledStrategiesAndResolvesPlaceholders() {
        InvalidRetryDelayRule pauses = new InvalidRetryDelayRule();
        String code = CONFIG + """
                jitter=1.5
                resilience4j.retry.instances.wire.enableRandomizedWait=true
                resilience4j.retry.instances.wire.randomizedWaitFactor=${jitter}
                """;
        verify(pauses, code, code.replace("=true", "=false"));
        verify(pauses, code, code.replace("1.5", "0.5"));
        assertThat(pauses.checkContext(sample(code.replace("jitter=1.5\n", "")))).isEmpty();
        String count = CONFIG + "resilience4j.retry.instances.api.max-attempts=";
        verify(new InvalidRetryAttemptsRule(), count + "0", count + "1");
        verify(new InvalidRetryAttemptsRule(), count + "${count:0}", count + "${count}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"failureRateThreshold", "slow-call-rate-threshold"})
    public void thresholdsArePercentagesWithVersionSpecificMinimum(String field) {
        String setting = CONFIG + "resilience4j.circuitbreaker.instances.mail." + field + "=";
        InvalidCircuitBreakerRule breaker = new InvalidCircuitBreakerRule();
        verify(breaker, setting + "101", setting + "100");
        verify(breaker, setting + "0", setting + "1");
        verify(breaker, BUILD + setting + "0.4", setting + "0.4");
    }

    @Test
    public void distinguishesZeroWaitFromAnEmptyLimit() {
        String bulk = CONFIG + "resilience4j.bulkhead.instances.mail.";
        String rate = CONFIG + "resilience4j.ratelimiter.instances.mail.";
        String pool = CONFIG + "resilience4j.thread-pool-bulkhead.instances.mail.";
        String time = CONFIG + "resilience4j.timelimiter.instances.mail.";
        verify(new InvalidBulkheadRule(), bulk + "maxConcurrentCalls=0", bulk + "maxWaitDuration=0ms");
        verify(new InvalidRateLimiterRule(), rate + "limitRefreshPeriod=0", rate + "timeoutDuration=0");
        verify(new InvalidThreadPoolBulkheadRule(), pool + "keepAliveDuration=-2s", pool + "keepAliveDuration=0");
        verify(new NegativeTimeLimiterTimeoutRule(), time + "timeoutDuration=-1ms", time + "timeoutDuration=0");
        verify(new InvalidEventBufferRule(), rate + "eventConsumerBufferSize=-1", rate + "eventConsumerBufferSize=1");
    }
}
