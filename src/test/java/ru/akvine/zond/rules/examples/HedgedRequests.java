package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class HedgedRequests {
    private HedgedRequests() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(908, """
                        import java.util.concurrent.*;
                        class Quote {
                            public String price(ExecutorService pool) throws Exception {
                                Future<String> reply = CompletableFuture.supplyAsync(() -> readPrice(), pool);
                                try {
                                    return reply.get(1, TimeUnit.SECONDS);
                                } catch (TimeoutException expired) {
                                    reply.cancel(true);
                                    throw expired;
                                }
                            }
                            private String readPrice() { return "100"; }
                        }
                        """,
                        "CompletableFuture.supplyAsync(() -> readPrice(), pool)", "pool.submit(this::readPrice)"),
                change(909, """
                        import java.util.concurrent.*;
                        class ReplicaQuery {
                            public String choose(CompletableFuture<String> first, CompletableFuture<String> backup) {
                                CompletableFuture<String> primary = first.exceptionally(error -> null);
                                String result = (String) CompletableFuture.anyOf(primary, backup).join();
                                backup.cancel(true);
                                return result;
                            }
                        }
                        """,
                        "backup.cancel(true);",
                        """
                        if (result == null) { return backup.join(); }
                                backup.cancel(true);
                        """));
    }
}
