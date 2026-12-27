package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;
import java.util.Map;

public final class RetryExamples {
    private RetryExamples() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(895, """
                        import java.util.UUID;
                        import org.springframework.http.*;
                        import org.springframework.web.client.RestTemplate;
                        import org.springframework.retry.annotation.Retryable;
                        class Charges {
                            private RestTemplate http;

                            @Retryable(maxAttempts = 3)
                            public String charge(String order, String reference) {
                                HttpHeaders headers = new HttpHeaders();
                                headers.set("Idempotency-Key", UUID.randomUUID().toString());
                                HttpEntity<String> data = new HttpEntity<>(order, headers);
                                return http.postForObject("/payments", data, String.class);
                            }
                        }
                        """,
                        "UUID.randomUUID().toString()", "reference"),
                file(896,
                        "src/main/resources/application.properties",
                        "resilience4j.retry.instances.inventory.max-attempts=0",
                        "resilience4j.retry.instances.inventory.max-attempts=2"),
                file(897,
                        "src/main/resources/application.properties",
                        "resilience4j.retry.instances.inventory.wait-duration=-5ms",
                        "resilience4j.retry.instances.inventory.wait-duration=200ms"),
                file(898,
                        "src/main/resources/application.properties",
                        "resilience4j.circuitbreaker.instances.inventory.slow-call-rate-threshold=150",
                        "resilience4j.circuitbreaker.instances.inventory.slow-call-rate-threshold=78"),
                file(899,
                        "src/main/resources/application.properties",
                        "resilience4j.bulkhead.instances.inventory.max-concurrent-calls=0",
                        "resilience4j.bulkhead.instances.inventory.max-concurrent-calls=8"),
                file(900,
                        "src/main/resources/application.properties",
                        """
                        resilience4j.thread-pool-bulkhead.instances.inventory.max-thread-pool-size=2
                        resilience4j.thread-pool-bulkhead.instances.inventory.core-thread-pool-size=4
                        """,
                        """
                        resilience4j.thread-pool-bulkhead.instances.inventory.max-thread-pool-size=16
                        resilience4j.thread-pool-bulkhead.instances.inventory.core-thread-pool-size=4
                        """),
                file(901,
                        "src/main/resources/application.properties",
                        "resilience4j.ratelimiter.instances.inventory.limit-for-period=0",
                        "resilience4j.ratelimiter.instances.inventory.limit-for-period=12"),
                file(902,
                        "src/main/resources/application.properties",
                        "resilience4j.timelimiter.instances.inventory.timeout-duration=-1ms",
                        "resilience4j.timelimiter.instances.inventory.timeout-duration=750ms"),
                file(903,
                        "src/main/resources/application.properties",
                        "resilience4j.retry.instances.inventory.event-consumer-buffer-size=-1",
                        "resilience4j.retry.instances.inventory.event-consumer-buffer-size=12"),
                new RuleExample(904,
                        Map.of("src/main/resources/application.properties", """
                        resilience4j.thread-pool-bulkhead.instances.inventory.core-thread-pool-size=0
                        resilience4j.thread-pool-bulkhead.instances.inventory.max-thread-pool-size=4
                        """, "build.gradle", """
                        plugins { id 'java' }
                        dependencies { implementation 'io.github.resilience4j:resilience4j-spring-boot2:1.7.0' }
                        """),
                        Map.of("src/main/resources/application.properties", """
                        resilience4j.thread-pool-bulkhead.instances.inventory.core-thread-pool-size=2
                        resilience4j.thread-pool-bulkhead.instances.inventory.max-thread-pool-size=4
                        """, "build.gradle", """
                        plugins { id 'java' }
                        dependencies { implementation 'io.github.resilience4j:resilience4j-spring-boot2:1.7.0' }
                        """)));
    }
}
