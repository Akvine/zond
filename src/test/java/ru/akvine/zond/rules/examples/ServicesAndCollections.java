package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.members;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;

public final class ServicesAndCollections {
    private ServicesAndCollections() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(420,
                        "void fill(List<Order> orders, ExecutorService pool)",
                        "pool.submit(() -> { for (Order o : orders) { o.setId(UUID.randomUUID()); } });",
                        "for (Order o : orders) { o.setId(UUID.randomUUID()); } pool.submit(() -> store(orders));"),
                method(421,
                        "Integer smallest(List<Integer> data)",
                        "List<Integer> copy = new ArrayList<>(data); Collections.sort(copy); return copy.get(0);",
                        "return Collections.min(data);"),
                members(422,
                        "private final ExecutorService pool = Executors.newFixedThreadPool(500);",
                        "private final ExecutorService pool = Executors.newFixedThreadPool(4);"),
                members(423, "private static ApplicationContext context;", "private ApplicationContext context;"),
                method(424,
                        "void visit(JsonNode node)",
                        "for (JsonNode child : node) { visit(child); }",
                        "Deque<JsonNode> remaining = new ArrayDeque<>(); remaining.push(node); while (!remaining.isEmpty()) { remaining.pop().forEach(remaining::push); }"),
                method(425,
                        "String nextCode(OrderRepository repository)",
                        "String code; do { code = randomCode(); } while (repository.existsByCode(code)); return code;",
                        "for (int i = 0; i < 10; i++) { String code = randomCode(); if (!repository.existsByCode(code)) { return code; } } throw new IllegalStateException();"),
                members(426,
                        "private final List<Long> ids = new Vector<>();",
                        "private final List<Long> ids = new ArrayList<>();"),
                method(427,
                        "void load(RestTemplate http, List<String> urls)",
                        "for (String url : urls) { consume(http.getForObject(url, String.class)); }",
                        "consume(http.postForObject(\"/batch\", urls, List.class));"),
                method(428,
                        "reactor.core.publisher.Mono<String> load(WebClient client)",
                        "String text = client.get().retrieve().bodyToMono(String.class).block(); return reactor.core.publisher.Mono.just(text);",
                        "return client.get().retrieve().bodyToMono(String.class);"),
                change(429,
                        "@Service class Users { UserRepository repo; @Transactional public List<User> all() { return repo.findAll(); } }",
                        "@Transactional", "@Transactional(readOnly=true)"),
                method(430,
                        "void show(Order order, ObjectMapper mapper) throws Exception",
                        "log.debug(\"Order {}\", mapper.writeValueAsString(order));",
                        "if (log.isDebugEnabled()) { log.debug(\"Order {}\", mapper.writeValueAsString(order)); }"),
                method(431,
                        "void sync(OrderRepository repository)",
                        "int page = 0; while (true) { Page<Order> batch = repository.findAll(PageRequest.of(page++, 100)); process(batch); if (!batch.hasNext()) { break; } }",
                        "walkById(repository, 100);"),
                change(432,
                        "interface Bills extends JpaRepository<Bill, Long> { @Query(value=\"SELECT id FROM bills ORDER BY RANDOM() LIMIT 1\", nativeQuery=true) List<Bill> active(); }",
                        "SELECT id FROM bills ORDER BY RANDOM() LIMIT 1", "SELECT id FROM bills ORDER BY id LIMIT 1"),
                change(433,
                        "interface Bills extends JpaRepository<Bill, Long> { @Query(value=\"SELECT id FROM bills WHERE LOWER(code)='x'\", nativeQuery=true) List<Bill> active(); }",
                        "SELECT id FROM bills WHERE LOWER(code)='x'", "SELECT id FROM bills WHERE code='x'"),
                method(434,
                        "long total(OrderRepository repository)",
                        "return repository.findAll().size();", "return repository.count();"),
                change(435,
                        "interface Orders extends JpaRepository<Order, Long> { @Query(\"select o from Order o\") Stream<Order> scan(); }",
                        "@Query", "@QueryHints(@QueryHint(name=\"org.hibernate.fetchSize\", value=\"100\")) @Query"),
                method(436, "void cleanup()", "evict(); System.gc();", "evict();"),
                change(437, """
                        import java.util.regex.Pattern;
                        class Keywords { public Pattern group() { return Pattern.compile("(shop", Pattern.CASE_INSENSITIVE); } }
                        """,
                        "\"(shop\"", "\"(shop)\""),
                method(438,
                        "Comparator<Item> byCount()",
                        "return (a, b) -> a.count() > b.count() ? 1 : -1;",
                        "return (a, b) -> Integer.compare(a.count(), b.count());"),
                change(439,
                        "@Entity class Cart { @Id @GeneratedValue Long id; @Override public int hashCode() { return Objects.hash(id); } }",
                        "Objects.hash(id)", "Cart.class.hashCode()"),
                method(440,
                        "int receive(InputStream in) throws IOException",
                        "in.close(); return in.read();", "try (in) { return in.read(); }"),
                method(441,
                        "void schedule(ScheduledExecutorService executor)",
                        "executor.scheduleAtFixedRate(() -> refresh(), 0, 5, TimeUnit.SECONDS);",
                        "executor.scheduleAtFixedRate(() -> { try { refresh(); } catch (RuntimeException e) { log.error(\"refresh\", e); } }, 0, 5, TimeUnit.SECONDS);"),
                change(442,
                        "class Work { private final Object a = new Object(); private final Object b = new Object(); public void first() { synchronized (a) { synchronized (b) { change(); } } } public void second() { synchronized (b) { synchronized (a) { close(); } } } }",
                        "synchronized (b) { synchronized (a)", "synchronized (a) { synchronized (b)"),
                method(443,
                        "void start(reactor.core.publisher.Flux<Row> rows)",
                        "rows.subscribe(this::store);", "rows.subscribe(this::store, this::onError);"),
                method(444,
                        "void write(ByteBufAllocator allocator)",
                        "ByteBuf data = allocator.buffer(); data.writeInt(7); process(data.readInt());",
                        "ByteBuf data = allocator.buffer(); try { data.writeInt(7); process(data.readInt()); } finally { data.release(); }"),
                method(445,
                        "void configure(ObjectMapper mapper)",
                        "mapper.enableDefaultTyping();", "mapper.deactivateDefaultTyping();"),
                method(446,
                        "void extract(ZipInputStream zip, OutputStream out) throws IOException",
                        "if (zip.getNextEntry() != null) { out.write(zip.readAllBytes()); }",
                        "if (zip.getNextEntry() != null) { copyLimited(zip, out, 65536); }"),
                method(447,
                        "String address(HttpServletRequest request)",
                        "return request.getHeader(\"X-Forwarded-For\");", "return request.getRemoteAddr();"),
                method(448,
                        "boolean matches(String line)",
                        "return line.matches(\"(x+)+\");", "return line.matches(\"x+\");"),
                change(449, """
                        @RestController class Sample {
                            private TemplateEngine templateEngine;
                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                templateEngine.process(text, context);
                            }
                        }
                        """,
                        "templateEngine.process(text, context);", "templateEngine.process(\"receipt\", context);"));
    }
}
