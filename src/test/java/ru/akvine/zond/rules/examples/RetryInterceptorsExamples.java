package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.pair;

import java.util.List;

public final class RetryInterceptorsExamples {
    private RetryInterceptorsExamples() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(924, """
                        import org.springframework.retry.policy.*;
                        import org.springframework.retry.support.RetryTemplate;
                        class RetryConfig {
                            public RetryTemplate template() {
                                RetryTemplate retry = new RetryTemplate();
                                retry.setRetryPolicy(new AlwaysRetryPolicy());
                                return retry;
                            }
                        }
                        """,
                        "new AlwaysRetryPolicy()", "new SimpleRetryPolicy(3)"),
                pair(925, """
                        import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
                        import org.springframework.retry.policy.SimpleRetryPolicy;
                        class Consumers {
                            public Object interceptor() {
                                return RetryInterceptorBuilder.stateless()
                                        .maxAttempts(3)
                                        .retryPolicy(new SimpleRetryPolicy(2))
                                        .build();
                            }
                        }
                        """,
                        """
                        import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
                        import org.springframework.retry.policy.SimpleRetryPolicy;
                        class Consumers {
                            public Object interceptor() {
                                return RetryInterceptorBuilder.stateless()
                                        .retryPolicy(new SimpleRetryPolicy(2))
                                        .build();
                            }
                        }
                        """));
    }
}
