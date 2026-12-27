package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.members;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class TransactionsAndFunctions {
    private TransactionsAndFunctions() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(450,
                        "src/test/java/shop/CartTest.java",
                        "class CartTest { @Mock private Cart cart; @Test public void totals() { when(cart.total()).thenReturn(2); assertEquals(2, cart.total()); } }",
                        "@ExtendWith(MockitoExtension.class) class CartTest { @Mock private Cart cart; @Test public void totals() { when(cart.total()).thenReturn(2); assertEquals(2, cart.total()); } }"),
                method(451,
                        "String read(String url)",
                        "return new RestTemplate().getForObject(url, String.class);",
                        "return shared.getForObject(url, String.class);"),
                change(452, """
                        @RestController class Sample {
                            private HttpSession session;
                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                session.setAttribute("screen", text);
                            }
                        }
                        """,
                        "session.setAttribute(\"screen\", text);", "session.setAttribute(\"screen\", \"shop\");"),
                method(453,
                        "void get(InputStream in, byte[] result) throws IOException",
                        "int pos = 0; while (pos < result.length) { pos += in.read(result, pos, result.length - pos); }",
                        "new DataInputStream(in).readFully(result);"),
                change(454,
                        "class App { public boolean reserve(int n) { return queue.offer(n); } public void batch() { check(reserve(1)); check(reserve(2)); check(reserve(3)); check(reserve(4)); reserve(5); } }",
                        "reserve(5);", "check(reserve(5));"),
                change(455,
                        "class Price { public int tax(int price) { return price / 5; } public void run(int amount) { tax(amount); } }",
                        "tax(amount);", "store(tax(amount));"),
                change(456, """
                        interface UserRepository extends JpaRepository<User, Long> { @Lock(LockModeType.PESSIMISTIC_WRITE) Optional<User> findById(Long id); }
                        @Service class Users { UserRepository repository; @Transactional public void rename(Long id) { User user = repository.findById(id).orElseThrow(); user.setAlias("x"); repository.save(user); } }
                        """,
                        "@Transactional",
                        "@Retryable(retryFor = PessimisticLockingFailureException.class) @Transactional"),
                change(457,
                        "@Service class Users { UserRepository repository; @Transactional(isolation=Isolation.SERIALIZABLE) public void rename(Long id) { User user = repository.findById(id).orElseThrow(); user.setAlias(\"x\"); repository.save(user); } }",
                        "@Transactional",
                        "@Retryable(retryFor = CannotSerializeTransactionException.class) @Transactional"),
                change(458, """
                        @Entity @Data class User { @Id Long id; @Version int version; String alias; }
                        interface UserRepository extends JpaRepository<User, Long> {}
                        @Service class Users { UserRepository repository; @Transactional public void rename(Long id) { User user = repository.findById(id).orElseThrow(); user.setAlias("x"); repository.save(user); } }
                        """,
                        "@Transactional", "@Retryable(retryFor = OptimisticLockingFailureException.class) @Transactional"),
                change(459,
                        "class Worker { private ExecutorService pool; @PreDestroy public void stop() { pool.shutdownNow(); } }",
                        "pool.shutdownNow();",
                        "pool.shutdown(); try { if (!pool.awaitTermination(20, TimeUnit.SECONDS)) { pool.shutdownNow(); } } catch (InterruptedException ex) { pool.shutdownNow(); Thread.currentThread().interrupt(); }"),
                change(460,
                        "@Service class ImportJob { @PostConstruct @Transactional public void init() { repository.save(order); } }",
                        "@PostConstruct @Transactional", "@EventListener(ApplicationReadyEvent.class) @Transactional"),
                change(461,
                        "@Service class Billing { @Async public final void run() { repository.save(item); } }",
                        "public final", "public"),
                change(462,
                        "@RestControllerAdvice class Errors { @ExceptionHandler(SQLException.class) public String error(SQLException e) { return e.getMessage(); } }",
                        "e.getMessage()", "\"storage unavailable\""),
                change(463, """
                        @Entity @Data class User { @Id Long id; String alias; }
                        interface UserRepository extends JpaRepository<User, Long> {}
                        @Service class Users { UserRepository repository; public void add(Long id) { User u = new User(); u.setId(id); repository.save(u); } }
                        """,
                        "Long id;", "Long id; @Version Long version;"),
                change(464, """
                        @Entity @Data class User { @Id Long id; @Version int version; String alias; }
                        interface UserRepository extends JpaRepository<User, Long> {}
                        @Service class Users { UserRepository repository; public void rename(Long id) { User user = repository.findById(id).orElseThrow(); user.setAlias("x"); } }
                        """,
                        "user.setAlias(\"x\");", "user.setAlias(\"x\"); repository.save(user);"),
                method(465, "List<String> tags()", "return List.of(\"ready\", null);", "return List.of(\"ready\");"),
                method(466,
                        "void subtract(List<String> first, List<String> skip)",
                        "for (String key : skip) { first.remove(key); }", "first.removeAll(new HashSet<>(skip));"),
                change(467, """
                        class OutOfStockException extends Exception {}
                        @Service class Stock { public void take() throws OutOfStockException { if (empty()) { throw new OutOfStockException(); } } }
                        """,
                        "extends Exception", "extends RuntimeException"),
                change(468, """
                        @ResponseStatus(HttpStatus.BAD_REQUEST) class InsufficientFundsException extends RuntimeException {}
                        @Service class Wallet { public void pay() { if (empty()) { throw new InsufficientFundsException(); } } }
                        """,
                        "HttpStatus.BAD_REQUEST", "HttpStatus.UNPROCESSABLE_ENTITY"),
                members(469,
                        "public Optional<List<String>> codes() { return Optional.of(idList()); }",
                        "public List<String> codes() { return idList(); }"),
                method(470,
                        "void report(List<Integer> data)",
                        "int min = Collections.min(data); int max = Collections.max(data); use(min, max);",
                        "IntSummaryStatistics stats = data.stream().mapToInt(Integer::intValue).summaryStatistics(); use(stats.getMin(), stats.getMax());"),
                method(471,
                        "void wake(Object signal)",
                        "signal.notifyAll();", "synchronized (signal) { signal.notifyAll(); }"),
                method(472, "String code(String text)", "return text.trim().intern();", "return text.trim();"),
                members(473,
                        "private final Map<Long, SoftReference<User>> cache = new HashMap<>();",
                        "private final Cache<Long, User> cache = Caffeine.newBuilder().maximumSize(256).build();"),
                method(474,
                        "List<User> next(UserRepository repository, int page)",
                        "return repository.findAll(PageRequest.of(page, 40)).getContent();",
                        "return repository.findFirst40ByIdAfterOrderById(page);"),
                new RuleExample(475,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, status VARCHAR(30));", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class User { @Id long id; String status; }
                        interface UserRepository extends JpaRepository<User, Long> { @Query("select u from User u where u.status <> 'INACTIVE'") List<User> active(); }
                        """),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, status VARCHAR(30) NOT NULL);", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class User { @Id long id; String status; }
                        interface UserRepository extends JpaRepository<User, Long> { @Query("select u from User u where u.status <> 'INACTIVE'") List<User> active(); }
                        """)),
                method(476,
                        "Optional<User> first(List<User> users)",
                        "return users.stream().peek(this::audit).findFirst();",
                        "users.forEach(this::audit); return users.stream().findFirst();"),
                method(477,
                        "int total(List<Integer> rows)",
                        "return rows.parallelStream().reduce(0, (a, b) -> a - b);",
                        "return -rows.parallelStream().reduce(0, Integer::sum);"),
                change(478, """
                        @Data class Region { private String name; }
                        class Index { private Map<Region, City> cities = new HashMap<>(); }
                        """,
                        "@Data class Region { private String", "@Value class Region { private final String"),
                method(479,
                        "Page<User> users(UserRepository repo, int page)",
                        "return repo.findAll(PageRequest.of(page, 30));",
                        "return repo.findAll(PageRequest.of(page, 30, Sort.by(\"id\")));"),
                method(480,
                        "ThreadPoolTaskExecutor create()",
                        "ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor(); pool.setCorePoolSize(4); pool.setMaxPoolSize(12); return pool;",
                        "ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor(); pool.setCorePoolSize(4); pool.setMaxPoolSize(12); pool.setQueueCapacity(50); pool.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy()); return pool;"),
                change(481,
                        "@Service class Users { UserRepository repository; @Transactional public void close() { int index = 0; Page<User> batch; do { batch = repository.findAll(PageRequest.of(index++, 100)); batch.forEach(this::change); } while (batch.hasNext()); } }",
                        "batch.forEach(this::change);", "batch.forEach(this::change); em.flush(); em.clear();"),
                change(482, """
                        interface UserRepository extends JpaRepository<User, Long> {}
                        class Purge { public void erase(UserRepository users) { users.deleteAll(); } }
                        """,
                        "deleteAll()", "deleteAllInBatch()"),
                change(483, """
                        @Entity @EntityListeners(AuditingEntityListener.class) class Stamp { @Id Long id; @CreatedDate Instant created; }
                        @Configuration class Database {}
                        """,
                        "@Configuration", "@Configuration @EnableJpaAuditing"),
                method(484,
                        "void select(List<User> users)",
                        "users.stream().filter(User::active).map(User::name);",
                        "users.stream().filter(User::active).map(User::name).forEach(this::show);"),
                method(485,
                        "int best(List<Integer> codes)",
                        "return codes.stream().max(Integer::max).orElse(0);",
                        "return codes.stream().max(Integer::compare).orElse(0);"));
    }
}
