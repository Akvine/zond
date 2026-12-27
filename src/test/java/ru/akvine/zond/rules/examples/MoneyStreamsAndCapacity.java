package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class MoneyStreamsAndCapacity {
    private MoneyStreamsAndCapacity() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(607,
                        "Money price()",
                        "return Money.of(80, \"USD\").add(Money.of(20, \"EUR\"));",
                        "return Money.of(80, \"USD\").add(Money.of(20, \"USD\"));"),
                method(608,
                        "BigDecimal total(BigDecimal price, BigDecimal quantity)",
                        "return price.setScale(2, RoundingMode.HALF_UP).multiply(quantity);",
                        "return price.multiply(quantity).setScale(2, RoundingMode.HALF_UP);"),
                change(609, """
                        class Tax {
                            public void pay(BigDecimal due) {
                                show(due.setScale(2, RoundingMode.DOWN));
                                debit(due.setScale(2, RoundingMode.HALF_UP));
                            }
                        }
                        """,
                        "RoundingMode.DOWN", "RoundingMode.HALF_UP"),
                method(610,
                        "BigDecimal tax(BigDecimal amount)",
                        "BigDecimal percent = BigDecimal.valueOf(18); return amount.multiply(percent);",
                        "BigDecimal percent = BigDecimal.valueOf(18); return amount.multiply(percent).movePointLeft(2);"),
                change(611, """
                        class Payroll {
                            public void distribute() {
                                BigDecimal total = new BigDecimal("100");
                                BigDecimal part = total.divide(BigDecimal.valueOf(3), 2, RoundingMode.HALF_UP);
                                for (int i = 0; i < 3; i++) { pay(i, part); }
                            }
                        }
                        """,
                        "\"100\"", "\"99\""),
                change(612, """
                        class Bank {
                            public void transfer(@Positive BigDecimal value) { debit(value); }
                            public void process() { transfer(new BigDecimal("-35")); }
                        }
                        """,
                        "\"-35\"", "\"35\""),
                change(613, """
                        @Entity class Account { @Id long id; BigDecimal balance; }
                        class Pay {
                            public void debit(Account a, BigDecimal amount) {
                                if (a.getBalance().compareTo(amount) >= 0) { a.setBalance(a.getBalance().subtract(amount)); }
                            }
                        }
                        """,
                        "@Id long id;", "@Id long id; @Version int version;"),
                change(614, """
                        class Pay {
                            @AllowedTransition(from=State.NEW, to=State.PAID)
                            public void debit(Order order) { if (order.getStatus() == State.NEW) { order.setStatus(State.RETURNED); } }
                        }
                        """,
                        "State.RETURNED", "State.PAID"),
                change(615, """
                        import reactor.core.publisher.Mono;
                        class Users {
                            private ReactiveCrudRepository<User, Long> db;
                            public Mono<Void> add(User user) { db.save(user); return Mono.empty(); }
                        }
                        """,
                        "db.save(user); return Mono.empty();", "return db.save(user).then();"),
                method(616,
                        "Mono<Integer> increment(Mono<Integer> items)",
                        "items.map(i -> i + 1); return items;", "return items.map(i -> i + 1);"),
                change(617, """
                        import reactor.core.publisher.Mono;
                        class Users {
                            private ReactiveCrudRepository<User, Long> db;
                            public Mono<Void> add(Mono<User> user) { return user.map(u -> db.save(u)).then(); }
                        }
                        """,
                        "user.map", "user.flatMap"),
                change(618, """
                        import reactor.core.publisher.Mono;
                        class Load {
                            public void run() { Mono<String> task = Mono.fromCallable(this::readFile); task.subscribe(); task.subscribe(); }
                        }
                        """,
                        "this::readFile);", "this::readFile).cache();"),
                change(619, """
                        import reactor.core.publisher.Mono;
                        class Users {
                            private ReactiveCrudRepository<User, Long> db;
                            @Transactional public Mono<Void> save(User user) { db.save(user).subscribe(); return Mono.empty(); }
                        }
                        """,
                        "db.save(user).subscribe(); return Mono.empty();", "return db.save(user).then();"),
                method(620,
                        "Flux<Row> load(Flux<Long> ids)",
                        "return ids.flatMap(this::read, Integer.MAX_VALUE);", "return ids.flatMap(this::read, 8);"),
                change(621, """
                        import reactor.core.publisher.Mono;
                        class Users {
                            private ReactiveCrudRepository<User, Long> db;
                            public Mono<User> store(User user) { return db.save(user).onErrorResume(ex -> Mono.empty()); }
                        }
                        """,
                        "onErrorResume(ex -> Mono.empty())", "doOnError(this::report)"),
                new RuleExample(622,
                        Map.of("src/main/resources/application.properties", """
                        database.max-connections=25
                        spring.datasource.hikari.maximum-pool-size=10
                        """, "k8s/deployment.yaml", """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          replicas: 3
                          template:
                            spec:
                              terminationGracePeriodSeconds: 30
                              containers:
                                - name: orders
                                  image: orders:1
                        """),
                        Map.of("src/main/resources/application.properties", """
                        database.max-connections=25
                        spring.datasource.hikari.maximum-pool-size=10
                        """, "k8s/deployment.yaml", """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          replicas: 2
                          template:
                            spec:
                              terminationGracePeriodSeconds: 30
                              containers:
                                - name: orders
                                  image: orders:1
                        """)),
                file(623,
                        "k8s/deployment.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: orders:1
                                  resources:
                                    limits:
                                      memory: 512Mi
                                  env:
                                    - name: JAVA_TOOL_OPTIONS
                                      value: -Xmx512m
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: orders:1
                                  resources:
                                    limits:
                                      memory: 512Mi
                                  env:
                                    - name: JAVA_TOOL_OPTIONS
                                      value: -Xmx256m
                        """),
                new RuleExample(624,
                        Map.of("src/main/resources/application.properties", """
                        server.shutdown=graceful
                        spring.lifecycle.timeout-per-shutdown-phase=25s
                        """, "k8s/deployment.yaml", """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          replicas: 3
                          template:
                            spec:
                              terminationGracePeriodSeconds: 10
                              containers:
                                - name: orders
                                  image: orders:1
                        """),
                        Map.of("src/main/resources/application.properties", """
                        server.shutdown=graceful
                        spring.lifecycle.timeout-per-shutdown-phase=25s
                        """, "k8s/deployment.yaml", """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          replicas: 3
                          template:
                            spec:
                              terminationGracePeriodSeconds: 45
                              containers:
                                - name: orders
                                  image: orders:1
                        """)),
                file(625,
                        "src/main/resources/application.properties",
                        """
                        spring.mvc.async.request-timeout=3s
                        spring.cloud.openfeign.client.config.catalog.readTimeout=5000
                        """,
                        """
                        spring.mvc.async.request-timeout=3s
                        spring.cloud.openfeign.client.config.catalog.readTimeout=1500
                        """),
                file(626,
                        "src/main/resources/application.properties",
                        """
                        resilience4j.retry.retry-aspect-order=20
                        resilience4j.timelimiter.time-limiter-aspect-order=10
                        resilience4j.retry.instances.orders.max-attempts=4
                        resilience4j.retry.instances.orders.wait-duration=2s
                        resilience4j.timelimiter.instances.orders.timeout-duration=4s
                        """,
                        """
                        resilience4j.retry.retry-aspect-order=20
                        resilience4j.timelimiter.time-limiter-aspect-order=10
                        resilience4j.retry.instances.orders.max-attempts=4
                        resilience4j.retry.instances.orders.wait-duration=2s
                        resilience4j.timelimiter.instances.orders.timeout-duration=12s
                        """),
                change(627, """
                        class Rebuild {
                            @Async @Scheduled(fixedRate=1000) public void run() throws Exception { Thread.sleep(2000); }
                        }
                        """,
                        "fixedRate=1000", "fixedRate=10000"),
                change(628, """
                        class Feed {
                            @Bean public NewTopic orders() { return TopicBuilder.name("orders").partitions(4).build(); }
                            @KafkaListener(topics="orders", concurrency="8") public void order(Order event) { send(event); }
                        }
                        """,
                        "concurrency=\"8\"", "concurrency=\"4\""),
                new RuleExample(629,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "create table users (id bigint primary key, email varchar(50));", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class Account { @Id Long id; String email; }
                        class UserDto { @Size(max=90) String email; }
                        class Mapper { public void copy(Account row, UserDto dto) { row.setEmail(dto.getEmail()); } }
                        """),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "create table users (id bigint primary key, email varchar(100));", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class Account { @Id Long id; String email; }
                        class UserDto { @Size(max=90) String email; }
                        class Mapper { public void copy(Account row, UserDto dto) { row.setEmail(dto.getEmail()); } }
                        """)),
                file(630,
                        "src/main/resources/application.properties",
                        """
                        spring.jpa.properties.hibernate.jdbc.time_zone=UTC
                        spring.datasource.url=jdbc:mysql://db/shop?serverTimezone=America/Chicago
                        """,
                        """
                        spring.jpa.properties.hibernate.jdbc.time_zone=UTC
                        spring.datasource.url=jdbc:mysql://db/shop?serverTimezone=UTC
                        """),
                new RuleExample(631,
                        Map.of("src/main/resources/application.properties", "spring.profiles.active=prod", "src/main/java/shop/Example.java", """
                        interface Delivery {}
                        @Service @Profile("local") class Mail implements Delivery {}
                        @Service class Checkout { @Autowired Delivery delivery; }
                        """),
                        Map.of("src/main/resources/application.properties", "spring.profiles.active=local", "src/main/java/shop/Example.java", """
                        interface Delivery {}
                        @Service @Profile("local") class Mail implements Delivery {}
                        @Service class Checkout { @Autowired Delivery delivery; }
                        """)),
                method(632, "double area()", "return 1e308 * 100.0;", "return 1e3 * 100.0;"),
                method(633,
                        "void refresh(EntityManager em)",
                        "Order order = new Order(); em.refresh(order);",
                        "Order order = em.find(Order.class, 1L); em.refresh(order);"),
                method(634,
                        "void list(EntityManager em)",
                        "em.close(); em.find(Order.class, 1L);", "em.find(Order.class, 1L); em.close();"),
                change(635, """
                        class Counter {
                            private int count;
                            public void run(ExecutorService pool) throws Exception { Future<?> first = pool.submit(() -> count); pool.submit(() -> count = 1); }
                        }
                        """,
                        "; pool.submit", "; first.get(); pool.submit"),
                change(636, """
                        class Counter {
                            private final AtomicInteger count = new AtomicInteger();
                            public void run(ExecutorService pool) { pool.submit(() -> count.set(count.get() + 1)); pool.submit(() -> count.incrementAndGet()); }
                        }
                        """,
                        "count.set(count.get() + 1)", "count.incrementAndGet()"),
                change(637, """
                        class Inbox {
                            private String payload;
                            private boolean ready;
                            public void run(ExecutorService pool) {
                                pool.submit(() -> { payload = receive(); ready = true; });
                                pool.submit(() -> { if (ready) { consume(payload); } });
                            }
                        }
                        """,
                        "private boolean ready", "private volatile boolean ready"),
                method(638,
                        "BigDecimal quota()",
                        "return new BigDecimal(\"10\").divide(new BigDecimal(\"3\"));",
                        "return new BigDecimal(\"10\").divide(new BigDecimal(\"3\"), 3, RoundingMode.HALF_UP);"),
                method(639,
                        "Stream<LocalDate> days()",
                        "return LocalDate.of(2026, 2, 1).datesUntil(LocalDate.of(2026, 1, 15));",
                        "return LocalDate.of(2026, 2, 1).datesUntil(LocalDate.of(2026, 2, 15));"),
                method(640,
                        "Mono<String> tenant()",
                        "return Mono.deferContextual(ctx -> Mono.just(ctx.get(\"org\"))).contextWrite(c -> c.delete(\"org\"));",
                        "return Mono.deferContextual(ctx -> Mono.just(ctx.get(\"org\"))).contextWrite(c -> c.put(\"org\", \"west\"));"),
                change(641, """
                        class Payments {
                            private OrderRepository repository;
                            @KafkaListener(topics="orders") public void record(Order value, Acknowledgment ack) { ack.acknowledge(); repository.save(value); }
                        }
                        """,
                        "ack.acknowledge(); repository.save(value);", "repository.save(value); ack.acknowledge();"),
                change(642, """
                        class Tasks {
                            private final ExecutorService fast = Executors.newSingleThreadExecutor();
                            private final ExecutorService slow = Executors.newSingleThreadExecutor();
                            public void run() {
                                fast.submit(() -> slow.submit(() -> 7).get());
                                slow.submit(() -> fast.submit(() -> 8).get());
                            }
                        }
                        """,
                        "slow.submit(() -> fast.submit(() -> 8).get());", "slow.submit(() -> 8);"));
    }
}
