package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.members;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class JmixAndResources {
    private JmixAndResources() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(386,
                        "@RestController class Orders { private UnconstrainedDataManager manager; @GetMapping(\"/orders\") public List<Order> all() { return manager.load(Order.class).all().list(); } }",
                        "UnconstrainedDataManager", "DataManager"),
                change(387,
                        "@Service class Orders { private DataManager dataManager; public void process(List<Order> orders) { for (Order order : orders) { consume(dataManager.load(User.class).id(order.ownerId()).one()); } } }",
                        "for (Order order : orders) { consume(dataManager.load(User.class).id(order.ownerId()).one()); }",
                        "consume(dataManager.load(User.class).ids(owners(orders)).list());"),
                change(388, """
                        @JmixEntity @Entity class Order { @ManyToOne User owner; public User getOwner() { return owner; } }
                        @Service class Orders { private DataManager dataManager; public void process(List<Order> orders) { List<Order> found = dataManager.load(Order.class).all().list(); for (Order o : found) { consume(o.getOwner().getName()); } } }
                        """,
                        "all().list()", "all().fetchPlan(\"orders-with-owner\").list()"),
                change(389,
                        "@Service class Orders { private DataManager dataManager; public void process(List<Order> orders) { for (Order order : orders) { dataManager.save(order); } } }",
                        "for (Order order : orders) { dataManager.save(order); }",
                        "dataManager.save(new SaveContext().saving(orders));"),
                change(390,
                        "@Service class Jobs { private Lock lock; @Transactional public void run() { lock.lock(); try { repo.save(item); } finally { lock.unlock(); } } }",
                        "@Transactional public void run()", "public void run()"),
                new RuleExample(391,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(70));", "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class User { @Id long id; String email; }
                        interface UserRepository extends JpaRepository<User, Long> { List<User> findByEmail(String email); }
                        """),
                        Map.of("src/main/resources/db/migration/V1__init.sql", """
                        CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(70));
                        CREATE INDEX ix_email ON users(email);
                        """, "src/main/java/shop/User.java", """
                        @Entity @Table(name="users") class User { @Id long id; String email; }
                        interface UserRepository extends JpaRepository<User, Long> { List<User> findByEmail(String email); }
                        """)),
                new RuleExample(392,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, email BIGINT);", "src/main/java/shop/User.java", "@Entity @Table(name=\"users\") class User { @Id long id; String email; }"),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(70));", "src/main/java/shop/User.java", "@Entity @Table(name=\"users\") class User { @Id long id; String email; }")),
                method(393, "int roll()", "return (int) Math.random() * 6;", "return (int) (Math.random() * 6);"),
                method(394,
                        "boolean after(String x, String y)",
                        "return x.compareTo(y) == 1;", "return x.compareTo(y) > 0;"),
                file(395,
                        "src/main/resources/application.properties",
                        "spring.jpa.properties.hibernate.enable_lazy_load_no_trans=true",
                        "spring.jpa.properties.hibernate.enable_lazy_load_no_trans=false"),
                file(396,
                        "src/main/resources/application.properties",
                        "spring.rabbitmq.listener.simple.acknowledge-mode=none",
                        "spring.rabbitmq.listener.simple.acknowledge-mode=auto"),
                change(397, """
                        @RestController class Sample {

                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                read(UUID.fromString(text));
                            }
                        }
                        """,
                        "read(UUID.fromString(text));",
                        "try { read(UUID.fromString(text)); } catch (IllegalArgumentException ex) { response.sendError(400); }"),
                method(398,
                        "Optional<User> find(long id)",
                        "try { return repo.findById(id); } catch (DataAccessException e) { return Optional.empty(); }",
                        "return repo.findById(id);"),
                change(399,
                        "@RestController class Orders { @GetMapping public void page(@RequestParam(required=false) int offset) { query(offset); } }",
                        "int offset", "Integer offset"),
                change(400,
                        "@Service class Dispatch { ApplicationEventPublisher publisher; public void notifyUser() { publisher.publishEvent(new Placed()); } @TransactionalEventListener public void after(Placed event) { send(); } }",
                        "public void notifyUser", "@Transactional public void notifyUser"),
                method(401,
                        "void export(Workbook book, OutputStream out) throws IOException",
                        "ByteArrayOutputStream bytes = new ByteArrayOutputStream(); book.write(bytes); out.write(bytes.toByteArray());",
                        "book.write(out);"),
                method(402,
                        "void export(Path file, List<Order> orders) throws IOException",
                        "StringBuilder csv = new StringBuilder(); for (Order o : orders) { csv.append(o.name()).append(\"\\n\"); } Files.writeString(file, csv.toString());",
                        "try (BufferedWriter out = Files.newBufferedWriter(file)) { for (Order o : orders) { out.write(o.name()); out.newLine(); } }"),
                change(403,
                        "@RestController class Documents { @GetMapping(\"/download\") public byte[] download() throws IOException { return Files.readAllBytes(file); } }",
                        "byte[] download() throws IOException { return Files.readAllBytes(file); }",
                        "Resource download() { return new FileSystemResource(file); }"),
                method(404,
                        "void publish(KafkaTemplate<String, byte[]> kafka, Path file) throws IOException",
                        "kafka.send(\"docs\", Files.readAllBytes(file));", "kafka.send(\"docs\", pointer(file));"),
                method(405,
                        "void send(Path file, OutputStream out) throws IOException",
                        "out.write(Files.readAllBytes(file));", "Files.copy(file, out);"),
                method(406,
                        "void download(RestTemplate rest, String url, OutputStream out) throws IOException",
                        "byte[] data = rest.getForObject(url, byte[].class); out.write(data);",
                        "rest.execute(url, HttpMethod.GET, null, r -> r.getBody().transferTo(out));"),
                change(407,
                        "@Entity class Document { @Id Long id; @Lob byte[] content; }",
                        "@Lob byte[] content;", "String objectKey;"),
                change(408,
                        "@Service class Files { private final Map<String, byte[]> cache = new HashMap<>(); public void save(MultipartFile file) throws IOException { cache.put(file.getName(), file.getBytes()); } }",
                        "byte[]> cache = new HashMap<>(); public void save(MultipartFile file) throws IOException { cache.put(file.getName(), file.getBytes());",
                        "String> cache = new HashMap<>(); public void save(MultipartFile file) throws IOException { cache.put(file.getName(), store(file));"),
                method(409,
                        "void parse(File tmp) throws IOException",
                        "tmp.deleteOnExit(); process(tmp);",
                        "try { process(tmp); } finally { Files.deleteIfExists(tmp.toPath()); }"),
                method(410,
                        "void deduplicate(List<String> codes)",
                        "List<String> result = new ArrayList<>(); for (String code : codes) { if (!result.contains(code)) { result.add(code); } } use(result);",
                        "Set<String> result = new LinkedHashSet<>(codes); use(result);"),
                method(411,
                        "Set<Integer> sample(int n, int bound, Random rng)",
                        "Set<Integer> picked = new HashSet<>(); while (picked.size() < n) { picked.add(rng.nextInt(bound)); } return picked;",
                        "List<Integer> items = range(bound); Collections.shuffle(items, rng); return new HashSet<>(items.subList(0, n));"),
                method(412,
                        "void fill(List<Integer> out, List<Integer> data)",
                        "for (int n : data) { out.add(n); Collections.sort(out); }",
                        "for (int n : data) { out.add(n); } Collections.sort(out);"),
                members(413,
                        "private static final Random random = new Random(); public void roll(int n) { for (int i = 0; i < n; i++) { emit(random.nextInt(10)); } }",
                        "public void roll(int n) { for (int i = 0; i < n; i++) { emit(ThreadLocalRandom.current().nextInt(10)); } }"),
                method(414,
                        "void running(List<Integer> data)",
                        "List<Integer> partial = new ArrayList<>(); for (int n : data) { partial.add(n); print(Collections.max(partial)); }",
                        "int max = Integer.MIN_VALUE; for (int n : data) { max = Math.max(max, n); print(max); }"),
                method(415,
                        "void ranks(List<String> data)",
                        "for (String key : data) { emit(key, data.indexOf(key)); }",
                        "Map<String, Integer> ranks = firstIndices(data); for (String key : data) { emit(key, ranks.get(key)); }"),
                method(416,
                        "String lookup(Map<String, String> values, String name)",
                        "if (values.containsKey(name)) { return values.get(name); } return \"none\";",
                        "return values.getOrDefault(name, \"none\");"),
                method(417,
                        "void prune(List<Long> active, List<Long> expired)",
                        "active.removeAll(expired);", "active.removeAll(new HashSet<>(expired));"),
                method(418,
                        "void drain(ArrayList<Item> work)",
                        "while (!work.isEmpty()) { handle(work.remove(0)); }",
                        "for (Item item : work) { handle(item); } work.clear();"),
                method(419,
                        "void display(List<LocalDate> dates)",
                        "for (LocalDate day : dates) { show(day.format(DateTimeFormatter.ofPattern(\"dd.MM.yyyy\"))); }",
                        "DateTimeFormatter fmt = DateTimeFormatter.ofPattern(\"dd.MM.yyyy\"); for (LocalDate day : dates) { show(day.format(fmt)); }"));
    }
}
