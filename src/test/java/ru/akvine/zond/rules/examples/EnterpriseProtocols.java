package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class EnterpriseProtocols {
    private EnterpriseProtocols() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(643, """
                        class Sales {
                            private Stock stock;
                            @Transactional("salesTx") public void reserve() {
                                stock.book();
                                throw new IllegalStateException();
                            }
                        }
                        class Stock {
                            private StockRepository repository;
                            @Transactional("stockTx") public void book() { repository.save(item); }
                        }
                        """,
                        "\"stockTx\"", "\"salesTx\""),
                change(644, """
                        class Hooks {
                            private ApplicationEventPublisher publisher;
                            @EventListener public void paid(Paid event) { publisher.publishEvent(new Paid()); }
                        }
                        """,
                        "new Paid()", "new Shipped()"),
                change(645, """
                        class Events {
                            private OrderRepository repository;
                            @KafkaListener(topics="inbox") public void accept(Order row, Acknowledgment ack) { repository.save(row); ack.nack(Duration.ofSeconds(2)); }
                        }
                        """,
                        "ack.nack(Duration.ofSeconds(2))", "ack.acknowledge()"),
                change(646, """
                        @Service class Report {
                            @Autowired private Titles titles;
                            private String title;
                            public Report() { title = titles.main(); }
                        }
                        """,
                        "public Report()", "@PostConstruct public void init()"),
                change(647, """
                        @Configuration @EnableRetry(order=100) @EnableTransactionManagement(order=10) class Config {}
                        @Service class Stock {
                            private OrderRepository repository;
                            @Transactional @Retryable(maxAttempts=3) public void update(Order order) { repository.save(order); }
                        }
                        """,
                        "order=100", "order=1"),
                new RuleExample(648,
                        Map.of("src/main/java/shop/Gateway.java", """
                        @Service class Gateway {
                            public Gateway(@Value("${shop.host}") String host) { connect(host); }
                        }
                        """, "src/main/resources/application.properties", """
                        shop.host=${shop.target}
                        shop.target=${shop.host}
                        """),
                        Map.of("src/main/java/shop/Gateway.java", """
                        @Service class Gateway {
                            public Gateway(@Value("${shop.host}") String host) { connect(host); }
                        }
                        """, "src/main/resources/application.properties", """
                        shop.host=${shop.target}
                        shop.target=localhost
                        """)),
                method(649,
                        "void apply(EntityTransaction tx)",
                        "tx.begin(); tx.commit(); tx.commit();", "tx.begin(); tx.commit();"),
                change(650, """
                        @Entity class Book { @Id long id; String title; }
                        class Shelf {
                            public void edit(EntityManager em) { Book book = em.find(Book.class, 1L); book.setTitle("Java"); em.detach(book); }
                        }
                        """,
                        "em.detach", "em.flush(); em.detach"),
                change(651, """
                        @Entity class Book { @Id long id; String title; }
                        class Shelf {
                            public void edit(EntityManager em) {
                                em.setFlushMode(FlushModeType.COMMIT);
                                Book book = em.find(Book.class, 1L); book.setTitle("Java");
                                em.createQuery("select b from Book b where b.title = 'Java'").getResultList();
                            }
                        }
                        """,
                        "em.createQuery", "em.flush(); em.createQuery"),
                file(652,
                        "src/main/resources/db/migration/V2__order.sql",
                        """
                        CREATE TABLE users (id BIGINT, email VARCHAR(80));
                        UPDATE users SET emali = 'new' WHERE id = 5;
                        """,
                        """
                        CREATE TABLE users (id BIGINT, email VARCHAR(80));
                        UPDATE users SET email = 'new' WHERE id = 5;
                        """),
                file(653,
                        "src/main/resources/db/migration/V2__order.sql",
                        """
                        CREATE TABLE users (id BIGINT, city VARCHAR(80));
                        ALTER TABLE users RENAME COLUMN city TO town;
                        UPDATE users SET city = 'west' WHERE id = 30;
                        """,
                        """
                        CREATE TABLE users (id BIGINT, city VARCHAR(80));
                        ALTER TABLE users RENAME COLUMN city TO town;
                        UPDATE users SET town = 'west' WHERE id = 30;
                        """),
                method(654, "void onSubscribe(Subscription upstream)", "upstream.request(0L);", "upstream.request(1L);"),
                change(655, """
                        class Orders {
                            private RestTemplate http;
                            @Transactional public void pay(Order order) { http.postForObject(url, order, String.class); throw new IllegalStateException(); }
                        }
                        """,
                        "http.postForObject(url, order, String.class);", "deferUntilCommit(order);"),
                method(656,
                        "void run(KafkaConsumer<String, Order> consumer, OrderRepository repository)",
                        "consumer.poll(timeout); consumer.commitSync(); repository.save(order);",
                        "consumer.poll(timeout); repository.save(order); consumer.commitSync();"),
                change(657, """
                        class Orders {
                            @Transactional @CachePut("orders") public Order save(Order order) {
                                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                                return order;
                            }
                        }
                        """,
                        "return order;", "throw new IllegalStateException();"),
                change(658, """
                        @FeignClient(name="orders") interface Client { @GetMapping("/orders") int count(); }
                        @RestController class Orders { @PostMapping("/orders") public int count() { return 3; } }
                        """,
                        "@PostMapping", "@GetMapping"),
                change(659, """
                        import org.mapstruct.*;
                        class Order { public String name; }
                        class View { public String fullName; }
                        @Mapper interface Views { @Mapping(source="nam", target="fullName") View copy(Order order); }
                        """,
                        "\"nam\"", "\"name\""),
                method(660, "LocalDate day()", "return LocalDate.of(2025, 2, 29);", "return LocalDate.of(2024, 2, 29);"),
                change(661, """
                        class Ledger {
                            private final Object debit = new Object();
                            private final Object credit = new Object();
                            public void take() { synchronized (debit) { add(); } }
                            public void add() { synchronized (credit) { update(); } }
                            public void cancel() { synchronized (credit) { undo(); } }
                            public void undo() { synchronized (debit) { update(); } }
                        }
                        """,
                        "synchronized (credit) { undo(); }", "synchronized (debit) { undo(); }"),
                change(662, """
                        class Jobs {
                            private final ThreadLocal<String> tenant = new ThreadLocal<>();
                            public void start(ExecutorService pool, String org) { pool.submit(() -> { tenant.set(org); send(); }); }
                        }
                        """,
                        "tenant.set(org); send();", "try { tenant.set(org); send(); } finally { tenant.remove(); }"),
                method(663,
                        "String read(StructuredTaskScope<String> scope) throws Exception",
                        "StructuredTaskScope.Subtask<String> task = scope.fork(this::readName); return task.get();",
                        "StructuredTaskScope.Subtask<String> task = scope.fork(this::readName); scope.join(); return task.get();"),
                method(664,
                        "void add(AtomicInteger counter)",
                        "int old = counter.get(); counter.compareAndSet(old, old + 1);", "counter.incrementAndGet();"),
                method(665,
                        "void remember(ConcurrentMap<String, Row> rows, String key, Row row)",
                        "Row known = rows.get(key); if (known == null) { rows.put(key, row); }",
                        "rows.putIfAbsent(key, row);"),
                change(666, """
                        class History {
                            private final AtomicReference<Entry> current = new AtomicReference<>();
                            public boolean replace(Entry next) {
                                Entry old = current.get();
                                CompletableFuture.runAsync(() -> { current.set(new Entry()); current.set(old); });
                                return current.compareAndSet(old, next);
                            }
                        }
                        """,
                        " current.set(old);", ""),
                method(667, "int mask(int word)", "return word << 32;", "return word << 5;"),
                change(668, """
                        class Token {
                            @CheckReturnValue public Token clean() { return new Token(); }
                            public void run() { clean(); }
                        }
                        """,
                        "{ clean(); }", "{ use(clean()); }"),
                change(669,
                        "class Header { private static String value; public void setValue(String value) { this.value = value; } }",
                        "static String", "String"),
                change(670,
                        "class Key implements java.io.Serializable { private Object readResolve() { return this; } }",
                        "private Object", "protected Object"),
                change(671, """
                        class Counter {
                            public int total(String... codes) { return codes.length; }
                            public int size() { return total(null); }
                        }
                        """,
                        "total(null)", "total()"),
                method(672,
                        "int parse(String value)",
                        "return Integer.valueOf(value);", "return Integer.parseInt(value);"),
                method(673,
                        "boolean equal(String left, CharSequence right)",
                        "return left.equals(right);", "return right != null && left.contentEquals(right);"),
                new RuleExample(674,
                        Map.of("library/price/Quote.java", """
                        package price;
                        public class Quote {
                            @Deprecated public int total(int value) { return value; }
                            public int total(String code) { return get(code); }
                            private int get(String code) { return 12; }
                        }
                        """, "src/main/java/shop/Example.java", """
                        import price.Quote;
                        class Cart { public int show(Quote q) { return q.total(9); } }
                        """),
                        Map.of("library/price/Quote.java", """
                        package price;
                        public class Quote {
                            @Deprecated public int total(int value) { return value; }
                            public int total(String code) { return get(code); }
                            private int get(String code) { return 12; }
                        }
                        """, "src/main/java/shop/Example.java", """
                        import price.Quote;
                        class Cart { public int show(Quote q) { return q.total("nine"); } }
                        """)),
                method(675,
                        "void prepare(java.net.HttpURLConnection connection)",
                        "connection.setFollowRedirects(false);", "connection.setInstanceFollowRedirects(false);"));
    }
}
