package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class DeploymentAndPersistence {
    private DeploymentAndPersistence() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(554,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:17
                        ENV JAVA_TOOL_OPTIONS="-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5100"
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        """,
                        """
                        FROM eclipse-temurin:17
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        """),
                file(555,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:17
                        ENV JAVA_TOOL_OPTIONS="-Dcom.sun.management.jmxremote.port=7199 -Dcom.sun.management.jmxremote.authenticate=false"
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        """,
                        """
                        FROM eclipse-temurin:17
                        ENV JAVA_TOOL_OPTIONS="-Dcom.sun.management.jmxremote.port=7199 -Dcom.sun.management.jmxremote.authenticate=true"
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        """),
                file(556,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:17
                        ENV JAVA_OPTS="-Xmx512m"
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        """,
                        """
                        FROM eclipse-temurin:17
                        ENV JAVA_TOOL_OPTIONS="-Xmx512m"
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        """),
                file(557,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:17
                        ENTRYPOINT java -jar app.jar
                        """,
                        """
                        FROM eclipse-temurin:17
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        """),
                file(558,
                        "src/main/resources/application.properties",
                        "client.ssl.trust-all=true", "client.ssl.trust-all=false"),
                file(559,
                        "src/main/resources/application.properties",
                        """
                        spring.kafka.properties.security.protocol=SASL_PLAINTEXT
                        spring.kafka.properties.sasl.mechanism=PLAIN
                        """,
                        """
                        spring.kafka.properties.security.protocol=SASL_SSL
                        spring.kafka.properties.sasl.mechanism=PLAIN
                        """),
                change(560, """
                        package shop.admin;
                        @Configuration @EnableWebSecurity class Security {
                            public void configure(HttpSecurity http) throws Exception {
                                http.authorizeRequests().antMatchers("/admin/**").authenticated().anyRequest().permitAll();
                            }
                        }
                        @RestController @RequestMapping("/admin/orders") class OrdersController { @GetMapping public int list() { return 1; } }
                        @RestController @RequestMapping("/admin/products") class ProductsController { @GetMapping public int list() { return 1; } }
                        @RestController @RequestMapping("/sales") class SalesController { @GetMapping public int list() { return 1; } }
                        """,
                        "\"/sales\"", "\"/admin/sales\""),
                change(561, """
                        @Configuration @EnableWebSecurity class Security {
                            public void configure(HttpSecurity http) throws Exception {
                                http.authorizeRequests().antMatchers("/admin/**").permitAll().anyRequest().authenticated();
                            }
                        }
                        @RestController @RequestMapping("/admin/products") class ProductsController { @GetMapping public int list() { return 1; } }
                        """,
                        "permitAll()", "authenticated()"),
                change(562,
                        "@Entity class Payment { @Id Long id; String maskedPan; String fullPan; }",
                        "String fullPan;", "String providerReference;"),
                change(563, """
                        import javax.servlet.Filter;
                        @Configuration class Startup {
                            @Bean public ThreadPoolTaskExecutor workers() {
                                ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
                                return pool;
                            }
                        }
                        """,
                        "return pool;",
                        """
                        pool.setWaitForTasksToCompleteOnShutdown(true);
                                return pool;
                        """),
                change(564, """
                        class Workers {
                            private final ThreadLocal<String> tenant = new InheritableThreadLocal<>();
                            private final ExecutorService executor = Executors.newFixedThreadPool(3);
                        }
                        """,
                        "new InheritableThreadLocal", "new ThreadLocal"),
                file(565,
                        "src/main/resources/keys/signing.pem",
                        """
                        -----BEGIN PRIVATE KEY-----
                        placeholder
                        -----END PRIVATE KEY-----
                        """,
                        """
                        -----BEGIN CERTIFICATE-----
                        placeholder
                        -----END CERTIFICATE-----
                        """),
                change(566, """
                        class Events {
                            private OrderRepository repository;
                            @TransactionalEventListener public void committed(Order order) { repository.save(order); }
                        }
                        """,
                        "@TransactionalEventListener",
                        "@Transactional(propagation=Propagation.REQUIRES_NEW) @TransactionalEventListener"),
                new RuleExample(567,
                        Map.of("src/main/java/shop/Example.java", """
                        class OrderService {
                            private BillingService billing;
                            @Transactional public void pay() { billing.record(); }
                        }
                        class BillingService {
                            @Transactional(propagation = Propagation.REQUIRES_NEW) public void record() { repository.save(order); }
                        }
                        """, "src/main/resources/application.properties", "spring.datasource.hikari.maximum-pool-size=1"),
                        Map.of("src/main/java/shop/Example.java", """
                        class OrderService {
                            private BillingService billing;
                            @Transactional public void pay() { billing.record(); }
                        }
                        class BillingService {
                            @Transactional(propagation = Propagation.REQUIRES_NEW) public void record() { repository.save(order); }
                        }
                        """, "src/main/resources/application.properties", "spring.datasource.hikari.maximum-pool-size=8")),
                change(568, """
                        package shop;
                        @Configuration @EnableJpaRepositories(basePackages="shop", transactionManagerRef="ordersTx") class DataConfig {}
                        interface OrderRepository extends JpaRepository<Order, Long> {}
                        class Checkout {
                            private OrderRepository repository;
                            @Transactional("auditTx") public void pay(Order order) { repository.save(order); }
                        }
                        """,
                        "\"auditTx\"", "\"ordersTx\""),
                change(569, """
                        class Writer {
                            @Transactional public void run() {
                                for (int i = 0; i < 3; i++) {
                                    try { repository.save(order); break; }
                                    catch (RuntimeException ex) { status.setRollbackOnly(); continue; }
                                }
                            }
                        }
                        """,
                        "continue;", "throw ex;"),
                change(570, """
                        class OrderService {
                            private BillingService billing;
                            @Transactional public void pay() { try { billing.record(); } catch (RuntimeException ex) { log.warn("billing", ex); } }
                        }
                        class BillingService {
                            @Transactional public void record() { repository.save(order); }
                        }
                        """,
                        "log.warn(\"billing\", ex);", "throw ex;"),
                change(571,
                        "class Reports { @Transactional(timeout=2) public void run() throws Exception { Thread.sleep(5000); } }",
                        "Thread.sleep(5000);", "prepareRows();"),
                change(572, """
                        class Events {
                            @TransactionalEventListener(fallbackExecution=true) public void onOrder(Order event) {
                                TransactionSynchronizationManager.registerSynchronization(sync);
                            }
                        }
                        """,
                        "fallbackExecution=true", "fallbackExecution=false"),
                change(573, """
                        class Service {
                            private EntityManager em;
                            @Transactional public void update(Order detached) { Order managed = em.merge(detached); detached.setStatus("PAID"); }
                        }
                        """,
                        "detached.setStatus", "managed.setStatus"),
                change(574, """
                        @Entity class Basket { @OneToMany(mappedBy="basket") List<Item> items; }
                        @Entity class Item { @ManyToOne Basket basket; }
                        class Orders { public void add(Basket b) { Item item = new Item(); b.getItems().add(item); } }
                        """,
                        "b.getItems().add(item);", "item.setBasket(b); b.getItems().add(item);"),
                change(575, """
                        @Entity @Table(name="users") class Account { @Id Long id; String email; @Version int version; }
                        interface AccountRepository extends JpaRepository<Account, Long> {
                            @Modifying @Query("update Account a set a.version = a.version + 1 where a.id = ?1 and a.version = ?2")
                            int bump(Long id, int version);
                        }
                        class Service { private AccountRepository db; public void run(Long id) { db.bump(id, 3); } }
                        """,
                        "db.bump(id, 3);", "if (db.bump(id, 3) == 0) { throw new Conflict(); }"),
                change(576, """
                        class Batch {
                            private OrderRepository orders;
                            public void remove() {
                                int page = 0;
                                while (true) {
                                    List<Order> rows = orders.findByStatus(OLD, PageRequest.of(page++, 25));
                                    if (rows.isEmpty()) { break; }
                                    orders.deleteAll(rows);
                                }
                            }
                        }
                        """,
                        "page++", "0"),
                change(577, """
                        @Entity @Table(name="users") class Account { @Id Long id; String email; @Version int version; }
                        interface AccountRepository extends JpaRepository<Account, Long> {
                            @Modifying @Query("update Account a set a.email = ?1 where a.id = ?2")
                            int rename(String email, Long id);
                        }
                        """,
                        "a.email = ?1", "a.email = ?1, a.version = a.version + 1"),
                method(578,
                        "void rename(EntityManager em, long id)",
                        "Order order = em.find(Order.class, id); order.setName(\"A\"); em.refresh(order);",
                        "Order order = em.find(Order.class, id); em.refresh(order); order.setName(\"A\");"),
                method(579,
                        "void persist(EntityManager em, Order order)",
                        "em.persist(order); em.clear();", "em.persist(order); em.flush(); em.clear();"),
                change(580, """
                        @Entity class Basket { @Id Long id; @OneToMany List<Item> items; @OneToMany List<Buyer> buyers; }
                        interface BasketRepository extends JpaRepository<Basket, Long> {
                            @Query("select b from Basket b join fetch b.items join fetch b.buyers") List<Basket> all();
                        }
                        """,
                        " join fetch b.buyers", ""),
                change(581, """
                        @Entity class Basket { @Id Long id; @OneToMany List<Item> items; @OneToMany List<Buyer> buyers; }
                        interface BasketRepository extends JpaRepository<Basket, Long> {
                            @EntityGraph(attributePaths={"items", "buyers"}) List<Basket> findAll();
                        }
                        """,
                        ", \"buyers\"", ""),
                new RuleExample(582,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "create table users (id bigint primary key, email varchar(100), version int);", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class Account { @Id Long id; String email; @Version int version; }
                        interface AccountRepository extends JpaRepository<Account, Long> {
                            Optional<Account> findByEmail(String email);
                        }
                        """),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "create table users (id bigint primary key, email varchar(100) unique, version int);", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class Account { @Id Long id; String email; @Version int version; }
                        interface AccountRepository extends JpaRepository<Account, Long> {
                            Optional<Account> findByEmail(String email);
                        }
                        """)));
    }
}
