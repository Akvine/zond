package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.ScheduledWithoutLockRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ScheduledScopePrecisionTest {
    private final ScheduledWithoutLockRule rule = new ScheduledWithoutLockRule();

    @Test
    public void distinguishesLocalRefreshFromPaymentEvenWhenBothLog() {
        List<Violation> findings = RuleTests.checkProject(rule, Map.of(
                "Jobs.java", """
                        class Jobs {
                            Snapshot snapshot;
                            Sources sources;
                            Payments payments;
                            @Scheduled public void reload() { snapshot = sources.fetch(); }
                            @Scheduled public void heartbeatLog() { log.info("{}", snapshot); }
                            @Scheduled public void debit() {
                                log.info("start");
                                payments.charge();
                            }
                            @Scheduled public void printOnly() { log.info("state"); }
                        }
                        """,
                "Sources.java", "interface Sources { @GetMapping Snapshot fetch(); }",
                "Payments.java", "interface Payments { void charge(); }"));
        assertThat(findings).extracting(Violation::line).containsExactly(7);
    }

    @Test
    public void refreshThroughAnotherBeanStillChecksTheRemoteEffect() {
        List<Violation> findings = RuleTests.checkProject(rule, Map.of(
                "Scheduler.java", """
                        class Scheduler {
                            Loader loader;
                            @Scheduled public void refresh() { loader.refresh(); }
                        }
                        """,
                "Loader.java", """
                        class Loader {
                            RestTemplate rest;
                            String value;
                            public void refresh() { value = rest.postForObject(url, request, String.class); }
                        }
                        """));
        assertThat(findings).singleElement().satisfies(item -> {
            assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(item.message()).contains("обновление каждой реплики");
        });
    }

    @Test
    public void delegatedExpirationDeleteIsDifferentFromDispatchOrMutation() {
        List<Violation> findings = RuleTests.checkProject(rule, Map.of(
                "Events.java", """
                        interface Events {
                            @Modifying @Query("delete from Item e where e.active = false and e.sent < :time")
                            int deleteBefore(Instant time);
                            @Modifying @Query("update Item set retries = retries + 1")
                            int increaseRetries();
                        }
                        """,
                "Jobs.java", """
                        class Jobs {
                            Events events;
                            @Scheduled public void cleanup() { events.deleteBefore(Instant.now()); }
                            @Scheduled public void mutate() { events.increaseRetries(); }
                            @Scheduled public void both() {
                                events.deleteBefore(Instant.now());
                                producer.send(current);
                            }
                        }
                        """));
        assertThat(findings).extracting(Violation::line).containsExactly(4, 5);
    }

    @Test
    public void tracesLocalReadOnlyViewAndDoesNotExemptCommandsWithAccessorPrefixes() {
        List<Violation> findings = RuleTests.checkProject(rule, Map.of(
                "Jobs.java", """
                        import java.util.Collections;
                        class Jobs {
                            Snapshot values;
                            Client client;
                            @Scheduled public void dump() { log.info("{}", values.snapshot()); }
                            @Scheduled public void issue() { log.info("start"); client.issueInvoice(); }
                            @Scheduled public void modify() { log.info("start"); client.getAndUpdate(); }
                            @Scheduled public void reference() { log.info("start"); values.forEach(client::charge); }
                        }
                        """,
                "Snapshot.java", """
                        import java.util.Collections;
                        class Snapshot {
                            Map<String, String> values;
                            public Map<String, String> snapshot() { return Collections.unmodifiableMap(values); }
                        }
                        """));
        assertThat(findings).extracting(Violation::line).containsExactly(6, 7, 8);
    }

    @Test
    public void followsAnImplementedGetHandlerWhenItWritesToTheDatabase() {
        assertThat(RuleTests.checkProject(rule, Map.of(
                "Jobs.java", """
                        class Jobs {
                            Handler handler;
                            @Scheduled public void run() { log.info("start"); handler.fetch(); }
                        }
                        """,
                "Handler.java", """
                        class Handler {
                            @GetMapping public void fetch() { repository.save(event); }
                        }
                        """))).hasSize(1);
    }
}
