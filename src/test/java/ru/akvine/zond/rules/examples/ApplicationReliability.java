package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class ApplicationReliability {
    private ApplicationReliability() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(523,
                        "void apply(Order order, String street, String city)",
                        "order.setStreet(street); order.setStreet(city);",
                        "order.setStreet(street); order.setCity(city);"),
                method(524,
                        "void store(JdbcTemplate jdbc)",
                        "List<Object[]> rows = List.<Object[]>of(new Object[]{null}); jdbc.batchUpdate(\"insert into tags(name) values (?)\", rows);",
                        "List<Object[]> rows = List.<Object[]>of(new Object[]{null}); jdbc.batchUpdate(\"insert into tags(name) values (?)\", rows, new int[]{Types.VARCHAR});"),
                file(525,
                        "src/main/resources/application.properties",
                        """
                        spring.datasource.url=jdbc:postgresql://localhost/shop
                        spring.jpa.properties.hibernate.jdbc.batch_size=50
                        """,
                        """
                        spring.datasource.url=jdbc:postgresql://localhost/shop?reWriteBatchedInserts=true
                        spring.jpa.properties.hibernate.jdbc.batch_size=50
                        """),
                method(526,
                        "void store(JdbcTemplate jdbc, List<Object[]> rows)",
                        "jdbc.batchUpdate(\"SET IDENTITY_INSERT tags ON; INSERT INTO tags(id) VALUES (?); SET IDENTITY_INSERT tags OFF\", rows);",
                        "jdbc.batchUpdate(\"INSERT INTO tags(id) VALUES (?)\", rows);"),
                new RuleExample(527,
                        Map.of("src/main/resources/application.properties", "spring.datasource.url=jdbc:mysql://localhost/shop", "src/main/java/shop/Config.java", "@Service class Writer { JdbcTemplate jdbc; public void write(List<Object[]> rows) { jdbc.batchUpdate(\"insert into tags(name) values (?)\", rows); } }"),
                        Map.of("src/main/resources/application.properties", "spring.datasource.url=jdbc:mysql://localhost/shop", "src/main/java/shop/Config.java", "@Service class Writer { JdbcTemplate jdbc; @Transactional public void write(List<Object[]> rows) { jdbc.batchUpdate(\"insert into tags(name) values (?)\", rows); } }")),
                method(528,
                        "void emit(Map<String, List<Item>> grouped)",
                        "grouped.forEach((key, items) -> { for (Item item : items) { show(UUID.nameUUIDFromBytes(key.getBytes()), item); } });",
                        "grouped.forEach((key, items) -> { UUID id = UUID.nameUUIDFromBytes(key.getBytes()); for (Item item : items) { show(id, item); } });"),
                change(529,
                        "@Service class Import { private DataSource dataSource; @Transactional public void run() throws SQLException { try (Connection c = dataSource.getConnection()) { write(c); } } }",
                        "try (Connection c = dataSource.getConnection()) { write(c); }",
                        "jdbcTemplate.update(\"delete from stage where processed = 1\");"),
                change(530,
                        "@RestController class Users { private final Map<Long, User> cache = new HashMap<>(); private UserService service; @GetMapping public synchronized User load(long id) { User user = service.load(id); if (cache.containsKey(id)) { return cache.get(id); } cache.put(id, user); return user; } }",
                        "User user = service.load(id); if (cache.containsKey(id)) { return cache.get(id); }",
                        "if (cache.containsKey(id)) { return cache.get(id); } User user = service.load(id);"),
                change(531,
                        "class Report { UserRepository users; public void show(long id) { print(id); save(id); } private void print(long id) { emit(users.findById(id)); } private void save(long id) { audit(users.findById(id)); } }",
                        "print(id); save(id);", "Optional<User> row = users.findById(id); emit(row); audit(row);"),
                change(532, """
                        enum Status { DRAFT, OPEN, CLOSED, REVOKED, PAID; public static Status byCode(String code) { for (Status s : values()) { if (s.name().equals(code)) { return s; } } return null; } }
                        class Report { public void run(List<String> codes) { for (String code : codes) { show(Status.byCode(code)); } } }
                        """,
                        "for (Status s : values()) { if (s.name().equals(code)) { return s; } } return null;",
                        "return index.get(code);"),
                change(533,
                        "class Mapper { public void inspect(Object row) { show(row.getClass().getDeclaredFields()); } public void batch(List<Object> rows) { for (Object row : rows) { inspect(row); } } }",
                        "row.getClass().getDeclaredFields()", "FIELDS.get(row.getClass())"),
                method(534,
                        "long sum(long n)",
                        "long total = 0; for (long i = 1; i <= n; i++) { total += i; } return total;",
                        "return n * (n + 1) / 2;"),
                change(535,
                        "class Sum { public long sum(long n) { if (n <= 0) { return 0; } return n + sum(n - 1); } }",
                        "return n + sum(n - 1);", "return n * (n + 1) / 2;"),
                method(536,
                        "long product(int n)",
                        "long result = 1; for (int i = 2; i <= n; i++) { result *= i; } return result;",
                        "long result = 1; for (int i = 2; i <= n; i++) { result = Math.multiplyExact(result, i); } return result;"),
                method(537,
                        "String load(Future<String> task) throws Exception",
                        "try { return task.get(5, TimeUnit.SECONDS); } catch (TimeoutException ex) { throw ex; }",
                        "try { return task.get(5, TimeUnit.SECONDS); } catch (TimeoutException ex) { task.cancel(true); throw ex; }"),
                method(538,
                        "byte[] allocate(DataInputStream input) throws IOException",
                        "int size = input.readInt(); return new byte[size];",
                        "int size = input.readInt(); if (size < 0 || size > 4096) { throw new IOException(); } return new byte[size];"),
                method(539,
                        "boolean matches(String text, String[] tags)",
                        "return text.matches(tags[0]);", "return text.matches(Pattern.quote(tags[0]));"),
                file(540,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        """,
                        """
                        FROM eclipse-temurin:21
                        ENTRYPOINT ["java", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]
                        """),
                change(541, """
                        @Configuration class Clocks { @Profile("dev") @Bean public Clock utc() { return Clock.systemUTC(); } }
                        @Service class Jobs { @Autowired @Qualifier("utc") private Clock clock; }
                        """,
                        "@Profile(\"dev\") ", ""),
                change(542, """
                        interface Queue {}
                        class MemoryQueue implements Queue {}
                        @Configuration class Config { @Bean public Queue queue() { return new MemoryQueue(); } }
                        @Service class Jobs { @Autowired MemoryQueue queue; }
                        """,
                        "@Bean public Queue", "@Bean public MemoryQueue"),
                change(543, """
                        class Animal {} class Dog extends Animal {} class Cat extends Animal {}
                        class Find { public Animal get() { Animal pet = new Dog(); return (Cat) pet; } }
                        """,
                        "(Cat) pet", "(Dog) pet"),
                new RuleExample(544,
                        Map.of("src/main/resources/application.properties", "shop.mode=external", "src/main/java/shop/Config.java", """
                        @Service @ConditionalOnProperty(name="shop.mode", havingValue="local") class Local implements Engine {}
                        @Service @ConditionalOnProperty(name="shop.mode", havingValue="remote") class Remote implements Engine {}
                        """),
                        Map.of("src/main/resources/application.properties", "shop.mode=remote", "src/main/java/shop/Config.java", """
                        @Service @ConditionalOnProperty(name="shop.mode", havingValue="local") class Local implements Engine {}
                        @Service @ConditionalOnProperty(name="shop.mode", havingValue="remote") class Remote implements Engine {}
                        """)),
                new RuleExample(545,
                        Map.of("src/main/resources/application.properties", "spring.config.import=classpath:extras/prices.properties", "src/main/resources/extras/terms.properties", "currency=USD"),
                        Map.of("src/main/resources/application.properties", "spring.config.import=classpath:extras/prices.properties", "src/main/resources/extras/prices.properties", "currency=USD")),
                new RuleExample(546,
                        Map.of("build.gradle", "java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }", "Dockerfile", """
                        FROM eclipse-temurin:17-jre
                        CMD ["java", "-jar", "app.jar"]
                        """),
                        Map.of("build.gradle", "java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }", "Dockerfile", """
                        FROM eclipse-temurin:21-jre
                        CMD ["java", "-jar", "app.jar"]
                        """)),
                change(547, """
                        import org.springframework.util.StopWatch;
                        class Timer { public void run(StopWatch timer) { timer.start(); try { task(); timer.stop(); } finally { timer.stop(); } } }
                        """,
                        "timer.start(); try { task(); timer.stop(); } finally { timer.stop(); }",
                        "timer.start(); try { task(); } finally { timer.stop(); }"),
                change(548,
                        "@Component class Jobs { TaskRepository tasks; RestTemplate http; @Scheduled(fixedRate=1000) public void send() { for (Task job : tasks.findAll()) { http.postForObject(\"/jobs\", job, String.class); } } }",
                        "http.postForObject(\"/jobs\", job, String.class);",
                        "try { http.postForObject(\"/jobs\", job, String.class); } catch (Exception ex) { log.error(\"job\", ex); }"),
                change(549, """
                        @RestController class Access { AuthenticationManager manager; @PostMapping("/login") public void login(@RequestBody Login command) { manager.authenticate(command.token()); } }
                        @Configuration class Auth { @Bean public SecurityFilterChain filter(HttpSecurity http) throws Exception { http.authorizeHttpRequests(a -> a.anyRequest().authenticated()); return http.build(); } }
                        """,
                        "a.anyRequest()", "a.requestMatchers(\"/login\").permitAll().anyRequest()"),
                change(550, """
                        class Task {}
                        class Runner { public void run(List<Task> tasks) { execute(tasks.get(0)); } }
                        """,
                        "execute(tasks.get(0));", "for (Task task : tasks) { execute(task); }"),
                file(551,
                        "build.gradle",
                        """
                        plugins { id 'org.springframework.boot' version '3.2.1' }
                        dependencies {
                            implementation 'org.springdoc:springdoc-openapi-ui:1.7.0'
                        }
                        """,
                        """
                        plugins { id 'org.springframework.boot' version '3.2.1' }
                        dependencies {
                            implementation 'org.springdoc:springdoc-openapi-starter-webmvc-ui:2.3.0'
                        }
                        """),
                file(552,
                        "build.gradle",
                        "plugins { id 'org.springframework.boot' version '2.5.1' }",
                        "plugins { id 'org.springframework.boot' version '4.1.1' }"),
                new RuleExample(553,
                        Map.of("helm/shop/Chart.yaml", """
                        apiVersion: v2
                        name: shop
                        version: 1.0.0
                        """, "helm/shop/values.yaml", """
                        database:
                          password: Demo-Only_1234
                        """),
                        Map.of("helm/shop/Chart.yaml", """
                        apiVersion: v2
                        name: shop
                        version: 1.0.0
                        """, "helm/shop/values.yaml", """
                        database:
                          existingSecret: db-settings
                        """)));
    }
}
