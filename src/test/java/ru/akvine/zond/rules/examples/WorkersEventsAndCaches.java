package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class WorkersEventsAndCaches {
    private WorkersEventsAndCaches() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(583, """
                        class Tasks {
                            private final ExecutorService pool = Executors.newFixedThreadPool(1);
                            public void start() {
                                for (int i = 0; i < 1; i++) { pool.submit(() -> pool.submit(() -> 7).get()); }
                            }
                        }
                        """,
                        "pool.submit(() -> pool.submit(() -> 7).get())", "pool.submit(() -> 7)"),
                change(584, """
                        class Tasks {
                            private final ExecutorService pool = Executors.newFixedThreadPool(3);
                            public void start() {
                                for (int i = 0; i < 3; i++) { pool.submit(() -> pool.submit(() -> 7).get()); }
                            }
                        }
                        """,
                        "pool.submit(() -> pool.submit(() -> 7).get())", "pool.submit(() -> 7)"),
                method(585,
                        "void save(CompletableFuture<Row> current)",
                        "current.thenAccept(this::saveRow); current.join();", "current.thenAccept(this::saveRow).join();"),
                change(586, """
                        class Send {
                            private ExecutorService pool;
                            private RestTemplate http;
                            public void run(String order) throws Exception {
                                Future<String> reply = pool.submit(() -> http.postForObject(url, order, String.class));
                                try { reply.get(1, TimeUnit.SECONDS); }
                                catch (TimeoutException ex) { http.postForObject(url, order, String.class); }
                            }
                        }
                        """,
                        "catch (TimeoutException ex) { http.postForObject(url, order, String.class); }",
                        "catch (TimeoutException ex) { throw ex; }"),
                method(587,
                        "void publish(List<Order> orders)",
                        "CompletableFuture.runAsync(() -> save(orders)); orders.clear();",
                        "CompletableFuture.runAsync(() -> save(orders)).join(); orders.clear();"),
                method(588,
                        "void load(EntityManagerFactory emf)",
                        "EntityManager em = emf.createEntityManager(); CompletableFuture.runAsync(() -> em.find(Order.class, 1L)); em.find(Order.class, 2L);",
                        "EntityManager em = emf.createEntityManager(); CompletableFuture.runAsync(() -> em.find(Order.class, 1L)).join(); em.find(Order.class, 2L);"),
                change(589, """
                        class Counter {
                            private final Object guard = new Object();
                            private int count;
                            public void add() { synchronized (guard) { count++; } }
                            public void reset() { synchronized (this) { count = 0; } }
                        }
                        """,
                        "synchronized (this)", "synchronized (guard)"),
                change(590, """
                        class Groups {
                            private final ConcurrentMap<String, List<Row>> map = new ConcurrentHashMap<>();
                            public void add(String key, Row row) { map.computeIfAbsent(key, k -> new ArrayList<>()).add(row); }
                        }
                        """,
                        "new ArrayList<>()", "new CopyOnWriteArrayList<>()"),
                change(591, """
                        class Inbox {
                            @KafkaListener(topics="inbox") public void onOrder(Order event, Acknowledgment ack) {
                                CompletableFuture.runAsync(() -> publish(event)); ack.acknowledge();
                            }
                        }
                        """,
                        "publish(event));", "publish(event)).join();"),
                change(592, """
                        class Payments {
                            private RestTemplate template;
                            @Retryable(maxAttempts=3) public void debit(Order order) { template.postForEntity("/debit", order, Receipt.class); }
                        }
                        """,
                        "maxAttempts=3", "maxAttempts=1"),
                change(593, """
                        class Payments {
                            private Delivery delivery;
                            @Retryable(maxAttempts=3) public void reserve() { delivery.run(); }
                        }
                        class Delivery { @Retryable(maxAttempts=4) public void run() { send(); } }
                        """,
                        "maxAttempts=4", "maxAttempts=1"),
                new RuleExample(594,
                        Map.of("src/main/resources/application.properties", """
                        spring.kafka.consumer.max-poll-records=50
                        spring.kafka.consumer.properties.max.poll.interval.ms=1200
                        """, "src/main/java/shop/Inbox.java", "class Inbox { @KafkaListener(topics=\"events\") public void load(Event event) throws Exception { Thread.sleep(100); } }"),
                        Map.of("src/main/resources/application.properties", """
                        spring.kafka.consumer.max-poll-records=50
                        spring.kafka.consumer.properties.max.poll.interval.ms=12000
                        """, "src/main/java/shop/Inbox.java", "class Inbox { @KafkaListener(topics=\"events\") public void load(Event event) throws Exception { Thread.sleep(100); } }")),
                change(595, """
                        class Inbox {
                            private ExecutorService pool = Executors.newFixedThreadPool(3);
                            @KafkaListener(topics="orders") public void load(Order event) { pool.submit(() -> apply(event)); }
                        }
                        """,
                        "pool.submit(() -> apply(event));", "apply(event);"),
                method(596,
                        "void send(KafkaTemplate<String, Event> kafka, Event event)",
                        "kafka.send(\"news\", \"east\", event); kafka.send(\"news\", \"west\", event);",
                        "kafka.send(\"news\", \"east\", event); kafka.send(\"archive\", \"west\", event);"),
                change(597, """
                        class Sender {
                            private KafkaTemplate<String, Event> kafka;
                            private OutboxRepository outbox;
                            public void send(Event event) throws Exception { kafka.send("orders", event); outbox.markSent(event.id()); }
                        }
                        """,
                        "kafka.send(\"orders\", event);", "kafka.send(\"orders\", event).get();"),
                change(598, """
                        class Job {
                            @SchedulerLock(name="orders", lockAtMostFor="PT2S") public void run() throws Exception { Thread.sleep(6000); }
                        }
                        """,
                        "PT2S", "PT20S"),
                change(599, """
                        record PaidEventV1(String id, long amount) {}
                        record PaidEventV2(String id, String amount) {}
                        """,
                        "String amount", "long amount"),
                change(600, """
                        import org.springframework.cache.annotation.*;
                        class Users {
                            @Cacheable(cacheNames="users", key="#id") public Profile load(Long id) { return users.get(id); }
                            @Cacheable("users") public String email(Long id) { return contacts.find(id); }
                        }
                        """,
                        "@Cacheable(\"users\")", "@Cacheable(\"emails\")"),
                change(601, """
                        import org.springframework.cache.annotation.*;
                        class Users {
                            @Cacheable(value="users", key="#id") public User load(String tenantId, int id) { return dao.get(tenantId, id); }
                        }
                        """,
                        "key=\"#id\"", "key=\"{#tenantId, #id}\""),
                change(602, """
                        import org.springframework.cache.annotation.*;
                        class Users {
                            @Cacheable(value="users", key="#id") public String name(int id, Locale locale) { return names.fetch(id, locale); }
                        }
                        """,
                        "key=\"#id\"", "key=\"{#id, #locale}\""),
                change(603, """
                        import org.springframework.cache.annotation.*;
                        class Users {
                            @Cacheable(cacheNames="users", key="#id") public Profile load(Long id) { return users.get(id); }
                            @CacheEvict(value="users", key="#email") public void delete(Long id, String email) { users.remove(id); }
                        }
                        """,
                        "key=\"#email\"", "key=\"#id\""),
                change(604, """
                        import org.springframework.cache.annotation.*;
                        class Users {
                            private RestTemplate http;
                            @Cacheable("users") public Profile load(Long id) { return http.getForObject("/users/{id}", Profile.class, id); }
                        }
                        """,
                        "@Cacheable(\"users\")", "@Cacheable(value=\"users\", sync=true)"),
                method(605,
                        "void expire(StringRedisTemplate redis)",
                        "redis.keys(\"order:*\");", "redis.delete(\"order:123\");"),
                method(606,
                        "void save(StringRedisTemplate redis, String key, String data)",
                        "redis.opsForValue().set(key, data); redis.expire(key, Duration.ofMinutes(3));",
                        "redis.opsForValue().set(key, data, Duration.ofMinutes(3));"));
    }
}
