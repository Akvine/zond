package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.codesmell.ManualServiceCreationRule;
import ru.akvine.zond.rules.concurrency.EarlySemaphoreReleaseRule;
import ru.akvine.zond.rules.concurrency.PutIfAbsentWithLogicRule;

import static org.assertj.core.api.Assertions.assertThat;

public class CompletionAndServicePrecisionTest {
    @Test
    public void aCompletionLogNeedsNoPermitButComputingItsArgumentsCanUseTheResource() {
        assertThat(RuleTests.lines(new EarlySemaphoreReleaseRule(), """
                class Sender {
                    Semaphore pending;
                    public void send(boolean trace) {
                        pending.acquire();
                        sender.send(value, (metadata, error) -> {
                            pending.release();
                            if (trace) {
                                log.debug("done {}", error == null);
                            }
                        });
                    }
                    public void process() {
                        pending.acquire();
                        pending.release();
                        log.info("remaining {}", resource.read());
                    }
                    public void more() {
                        pending.acquire();
                        pending.release();
                        if (trace) {
                            log.info("done");
                        } else {
                            write();
                        }
                    }
                }
                """)).containsExactly(14, 19);
    }

    @Test
    public void publishingAFutureAllowsWaitersToTakeACopyButNotToRaceAWrite() {
        assertThat(RuleTests.lines(new PutIfAbsentWithLogicRule(), """
                import java.util.concurrent.*;
                class Cache {
                    ConcurrentMap<String, CompletableFuture<String>> tasks;
                    public CompletableFuture<String> run(String key) {
                        CompletableFuture<String> next = new CompletableFuture<>();
                        CompletableFuture<String> old = tasks.putIfAbsent(key, next);
                        if (old != null) {
                            return old.copy();
                        }
                        start(next);
                        return next.copy();
                    }
                    public void overwrite(String key) {
                        CompletableFuture<String> old = tasks.putIfAbsent(key, new CompletableFuture<>());
                        if (old != null) {
                            old.complete("wrong answer");
                        }
                    }
                    public void conflict(String key) {
                        {
                            CompletableFuture<String> first = tasks.putIfAbsent(key, new CompletableFuture<>());
                        }
                        {
                            String first = get();
                            if (first != null) {
                                print(first);
                            }
                        }
                    }
                }
                """)).containsExactly(15);
    }

    @Test
    public void thePackageDistinguishesFrameworkAdaptersFromInjectedServices() {
        ManualServiceCreationRule rule = new ManualServiceCreationRule();
        assertThat(RuleTests.lines(rule, """
                import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
                class Configurer {
                    public void configure() {
                        new DefaultOAuth2UserService();
                        new org.springframework.core.convert.support.DefaultConversionService();
                        new ReportService();
                    }
                }
                """)).containsExactly(6);
        assertThat(RuleTests.lines(rule, """
                import app.security.DefaultOAuth2UserService;
                class Login {
                    public Object create() { return new DefaultOAuth2UserService(); }
                }
                """)).containsExactly(3);
    }
}
