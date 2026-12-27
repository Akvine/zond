package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.members;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;

public final class PersistenceAndConcurrency {
    private PersistenceAndConcurrency() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(156,
                        "void unpack(ZipEntry entry, Path dir, InputStream data) throws IOException",
                        "Path target = dir.resolve(entry.getName()); Files.copy(data, target);",
                        """
                        Path target = dir.resolve(entry.getName()).normalize();
                        if (!target.startsWith(dir)) { throw new IOException(); }
                        Files.copy(data, target);
                        """),
                change(157, """
                        @Service class Notifier {
                            private Notifier proxy;
                            public void queue() { this.send(); }
                            @Async public void send() { publish(); }
                        }
                        """,
                        "this.send()", "proxy.send()"),
                members(158,
                        "private final RestTemplate client = new RestTemplate();",
                        "private final RestTemplate client = configuredClient();"),
                change(159, """
                        interface TaskRepository extends JpaRepository<Task, Long> {
                            @Modifying @Query("delete from Task t where t.done = true") int deleteDone();
                        }
                        """,
                        "@Modifying", "@Transactional @Modifying"),
                change(160, """
                        @Component class Statistics {
                            private TotalRepository totals;
                            @EventListener public void update(OrderSaved event) { totals.save(event.totals()); }
                        }
                        """,
                        "@EventListener", "@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)"),
                method(161,
                        "CompletableFuture<Long> total(Executor io)",
                        "return CompletableFuture.supplyAsync(this::compute);",
                        "return CompletableFuture.supplyAsync(this::compute, io);"),
                change(162, """
                        @RestController class Topics {
                            private final TopicRepository topics;
                            public Topics(TopicRepository topics) { this.topics = topics; }
                            @GetMapping public Object list() { return topics.findAll(); }
                        }
                        """,
                        "TopicRepository", "TopicService"),
                change(163,
                        "class Items { private ItemRepository items; public boolean has(Long id) { return items.findById(id).isPresent(); } }",
                        "findById(id).isPresent()", "existsById(id)"),
                change(164, """
                        @Service class Printer {
                            private ApplicationContext context;
                            private Formatter formatter;
                            public String label(int index) { return context.getBean(Formatter.class).format(index); }
                        }
                        """,
                        "context.getBean(Formatter.class)", "formatter"),
                change(165,
                        "@Entity class Label { @ManyToOne(cascade = CascadeType.REMOVE) private Shelf shelf; }",
                        "REMOVE", "MERGE"),
                change(166,
                        "@Entity class Label { @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id; }",
                        "IDENTITY", "SEQUENCE"),
                change(167,
                        "@Entity class Shelf { @OneToMany private Set<Label> labels; }",
                        "@OneToMany", "@OneToMany(mappedBy = \"shelf\")"),
                change(168,
                        "@Entity class Shelf { @ManyToMany private List<Label> labels; }",
                        "List<Label>", "Set<Label>"),
                members(169, "private double unitPrice;", "private BigDecimal unitPrice;"),
                change(170, """
                        @Entity class Basket {
                            @OneToMany(orphanRemoval = true) private List<Line> lines = new ArrayList<>();
                            public void replace(List<Line> input) { this.lines = new ArrayList<>(input); }
                        }
                        """,
                        "this.lines = new ArrayList<>(input);", "lines.clear(); lines.addAll(input);"),
                method(171,
                        "void write(Lock guard)",
                        "guard.lock(); sync(); guard.unlock();",
                        "guard.lock(); try { sync(); } finally { guard.unlock(); }"),
                method(172,
                        "void fill(ConcurrentMap<Long, Tag> tags, Long id, Tag tag)",
                        "if (!tags.containsKey(id)) { tags.put(id, tag); }", "tags.putIfAbsent(id, tag);"),
                change(173, """
                        @Service class Active {
                            private final Map<Long, Task> map = new HashMap<>();
                            public void add(long id, Task task) { map.put(id, task); }
                        }
                        """,
                        "new HashMap<>", "new ConcurrentHashMap<>"),
                method(174,
                        "List<Long> collect(List<Row> rows)",
                        """
                        List<Long> result = new ArrayList<>();
                        rows.parallelStream().forEach(row -> result.add(row.id()));
                        return result;
                        """,
                        "return rows.parallelStream().map(Row::id).toList();"),
                change(175, """
                        @Component class Streams {
                            private Client client;
                            public Client get() { if (client == null) { client = open(); } return client; }
                        }
                        """,
                        "public Client get", "public synchronized Client get"),
                change(176, """
                        @Service class Export {
                            private Executor executor;
                            public void schedule() { new Thread(this::emit).start(); }
                        }
                        """,
                        "new Thread(this::emit).start();", "executor.execute(this::emit);"),
                method(177,
                        "String text(byte[] bytes)",
                        "return new String(bytes);", "return new String(bytes, StandardCharsets.UTF_8);"),
                method(178,
                        "BigDecimal average(BigDecimal sum, BigDecimal quantity)",
                        "return sum.divide(quantity);", "return sum.divide(quantity, 2, RoundingMode.HALF_UP);"),
                method(179,
                        "void count(List<Order> orders)",
                        "Stream<Order> items = orders.stream(); recordTotal(items.count()); items.forEach(this::send);",
                        "recordTotal(orders.size()); orders.forEach(this::send);"),
                method(180,
                        "void create(File target) throws IOException",
                        "target.mkdirs();", "if (!target.mkdirs() && !target.isDirectory()) { throw new IOException(); }"),
                members(181,
                        "public boolean equals(Example other) { return other == this; }",
                        "@Override public boolean equals(Object other) { return other == this; }"),
                change(182, """
                        class Roster {
                            private final List<Long> teams = new ArrayList<>();
                            public List<Long> getTeams() { return teams; }
                        }
                        """,
                        "return teams;", "return List.copyOf(teams);"),
                method(183,
                        "String normalize(String key)",
                        "return key.toLowerCase();", "return key.toLowerCase(Locale.ROOT);"),
                method(184,
                        "Instant later(Instant start)",
                        "return start.plus(2, ChronoUnit.MONTHS);",
                        "return start.atZone(ZoneOffset.UTC).plusMonths(2).toInstant();"),
                method(185,
                        "int slot(String key, int buckets)",
                        "return Math.abs(key.hashCode()) % buckets;", "return Math.floorMod(key.hashCode(), buckets);"),
                change(186,
                        "@Builder class Order { private List<Long> ids = new ArrayList<>(); }",
                        "private List", "@Builder.Default private List"),
                method(187,
                        "void open()",
                        "try { read(); } catch (IOException ex) { log.error(ex.getMessage()); }",
                        "try { read(); } catch (IOException ex) { log.error(\"Read failed\", ex); }"),
                method(188,
                        "void report(int done, int total)",
                        "log.info(\"Completed {}\", done, total);", "log.info(\"Completed {} of {}\", done, total);"));
    }
}
