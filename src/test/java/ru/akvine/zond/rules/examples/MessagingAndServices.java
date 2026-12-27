package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class MessagingAndServices {
    private MessagingAndServices() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                new RuleExample(358,
                        Map.of("build.gradle", """
                        plugins { id 'org.springframework.boot' version '2.7.4' }
                        dependencies {
                            implementation 'org.springframework.boot:spring-boot-starter-web'
                        }
                        """, "src/main/resources/application.properties", "server.port=8083"),
                        Map.of("build.gradle", """
                        plugins { id 'org.springframework.boot' version '2.7.4' }
                        dependencies {
                            implementation 'org.springframework.boot:spring-boot-starter-web'
                        }
                        """, "src/main/resources/application.properties", """
                        server.port=8083
                        server.shutdown=graceful
                        """)),
                file(359,
                        "src/main/resources/application.properties",
                        "billing.url=http://api.my-company.org/payments",
                        "billing.url=https://api.my-company.org/payments"),
                change(360,
                        "@Configuration class Dates { @Bean public SimpleDateFormat day() { return new SimpleDateFormat(\"yyyy-MM-dd\"); } }",
                        "@Bean", "@Bean @Scope(\"prototype\")"),
                change(361,
                        "@Service class Export { private final ObjectMapper mapper; public String write(Order order) { mapper.enable(SerializationFeature.INDENT_OUTPUT); return mapper.writeValueAsString(order); } }",
                        "mapper.enable(SerializationFeature.INDENT_OUTPUT); return mapper.",
                        "return mapper.writerWithDefaultPrettyPrinter()."),
                method(362,
                        "void apply(List<Order> orders, List<Price> prices)",
                        "for (Order order : orders) { prices.stream().filter(p -> p.getId().equals(order.getPriceId())).findFirst().ifPresent(order::setPrice); }",
                        "Map<Long, Price> byId = index(prices); for (Order order : orders) { order.setPrice(byId.get(order.getPriceId())); }"),
                change(363,
                        "@Component class Handler { @KafkaListener(topics=\"orders\") public void on(Order message) { try { handle(message); } catch (Exception e) { log.error(\"order\", e); } } }",
                        "log.error(\"order\", e);", "throw new IllegalStateException(e);"),
                change(364,
                        "@Component class Handler { @KafkaListener(topics=\"orders\") public void on(Order message) { handle(message); } }",
                        "@KafkaListener", "@RetryableTopic(attempts=\"3\") @KafkaListener"),
                change(365,
                        "@Service class Checkout { KafkaTemplate<String, Order> kafka; @Transactional public void pay(Order order) { repo.save(order); kafka.send(\"paid\", order); } }",
                        "kafka.send(\"paid\", order);", "outbox.save(event(order));"),
                method(366,
                        "void notify(KafkaTemplate<String, Order> kafka, Order order) throws Exception",
                        "kafka.send(\"orders\", order);", "kafka.send(\"orders\", order).get();"),
                change(367,
                        "@Component class Handler { @KafkaListener(topics=\"orders\") public void on(Order message, Acknowledgment ack) { ack.acknowledge(); handle(message); } }",
                        "ack.acknowledge(); handle(message);", "handle(message); ack.acknowledge();"),
                change(368,
                        "@Component class Handler { @KafkaListener(topics=\"orders\") public void on(Order message) { repository.save(new OrderRecord(message)); } }",
                        "repository.save", "if (repository.existsByEventId(message.id())) { return; } repository.save"),
                new RuleExample(369,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(100));", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class User { @Id long id; String email; }
                        interface Users extends JpaRepository<User, Long> { boolean existsByEmail(String email); }
                        @Service class Signup { Users users; public void create(User u) { if (!users.existsByEmail(u.email)) { users.save(u); } } }
                        """),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(100) UNIQUE);", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class User { @Id long id; String email; }
                        interface Users extends JpaRepository<User, Long> { boolean existsByEmail(String email); }
                        @Service class Signup { Users users; public void create(User u) { if (!users.existsByEmail(u.email)) { users.save(u); } } }
                        """)),
                change(370, """
                        @Entity @Data class Account { @Id Long id; int cents; }
                        interface Accounts extends JpaRepository<Account, Long> {}
                        @Service class Ledger { Accounts accounts; @Transactional public void add(long id) { Account a = accounts.findById(id).orElseThrow(); a.setCents(a.getCents() + 1); accounts.save(a); } }
                        """,
                        "int cents;", "int cents; @Version long version;"),
                change(371, """
                        @Service class Stock { @Transactional public void take() { reserve(); } }
                        @Service class Cart { Stock stock; @Transactional public void buy() { try { stock.take(); } catch (RuntimeException e) { log.warn("stock", e); } } }
                        """,
                        "log.warn(\"stock\", e);", "throw e;"),
                new RuleExample(372,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, status VARCHAR(4));", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class User { @Id long id; @Enumerated(EnumType.STRING) Status status; }
                        enum Status { NEW, CONFIRMED }
                        """),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, status VARCHAR(20));", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class User { @Id long id; @Enumerated(EnumType.STRING) Status status; }
                        enum Status { NEW, CONFIRMED }
                        """)),
                new RuleExample(373,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, name VARCHAR(30));", "src/main/java/shop/User.java", "@Entity @Table(name=\"users\") class User { @Id long id; @Size(max=50) String name; }"),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, name VARCHAR(50));", "src/main/java/shop/User.java", "@Entity @Table(name=\"users\") class User { @Id long id; @Size(max=50) String name; }")),
                change(374,
                        "@Service class Users { private final Map<Long, User> cache = new ConcurrentHashMap<>(); public void save(User user) { cache.put(user.getId(), user); } }",
                        "public void save",
                        "@Scheduled(fixedRate=60000) public void clear() { cache.clear(); } public void save"),
                change(375,
                        "@Service class Users { @Cacheable(\"users\") public User load(long id) { return repo.findById(id).orElseThrow(); } public void update(long id) { repo.refresh(id); } }",
                        "public void update", "@CacheEvict(\"users\") public void update"),
                change(376,
                        "@Service class Users { @Transactional @CacheEvict(\"users\") public void update(long id) { repo.refresh(id); } }",
                        "@Transactional", "@TransactionalEventListener(phase=TransactionPhase.AFTER_COMMIT)"),
                change(377, """
                        @Service class Users { @Cacheable("users") public User load(long id) { return repo.findById(id).orElseThrow(); } }
                        @Service class View { Users users; public void show(long id) { User user = users.load(id); user.setCity("Omsk"); } }
                        """,
                        "users.load(id);", "users.load(id).copy();"),
                change(378,
                        "@Configuration class Access { public void setup(HttpSecurity http) { http.authorizeHttpRequests(a -> a.requestMatchers(\"/catalog/**\").permitAll().requestMatchers(\"/catalog/edit\").authenticated()); } }",
                        "requestMatchers(\"/catalog/**\").permitAll().requestMatchers(\"/catalog/edit\").authenticated()",
                        "requestMatchers(\"/catalog/edit\").authenticated().requestMatchers(\"/catalog/**\").permitAll()"),
                change(379,
                        "@RestController class Visits { private VisitRepository repository; @GetMapping(\"/visits\") public void add() { repository.save(new Visit()); } }",
                        "@GetMapping", "@PostMapping"),
                change(380,
                        "@RestController class Users { @GetMapping(\"/sign-in\") public void login(@RequestParam String password) { authenticate(password); } }",
                        "@RequestParam", "@RequestHeader"),
                file(381,
                        "build.gradle",
                        """
                        dependencies {
                            implementation 'org.yaml:snakeyaml:1.33'
                        }
                        """,
                        """
                        dependencies {
                            implementation 'org.yaml:snakeyaml:2.2'
                        }
                        """),
                change(382, """
                        @EnableMethodSecurity class Config {}
                        @Entity class Order { @Id Long id; Long ownerId; }
                        interface OrderRepository extends JpaRepository<Order, Long> {}
                        @RestController class Orders { OrderRepository repository; @GetMapping("/orders/{id}") public Order order(@PathVariable Long id) { return repository.findById(id).orElseThrow(); } }
                        """,
                        "findById(id)", "findByIdAndOwnerId(id, currentUserId())"),
                change(383,
                        "@Component class Jobs { @Scheduled(fixedRate=1000) public void push() { deliver(); } @Scheduled(fixedRate=2000) public void load() { fetch(); } }",
                        "@Scheduled(fixedRate=2000)", ""),
                method(384,
                        "void run(String user)",
                        "MDC.put(\"user\", user); deliver();",
                        "MDC.put(\"user\", user); try { deliver(); } finally { MDC.remove(\"user\"); }"),
                change(385,
                        "@RestController class Orders { @GetMapping public Page<Order> all(@RequestParam int size) { return repo.findAll(PageRequest.of(0, size)); } }",
                        "0, size", "0, Math.min(size, 100)"));
    }
}
