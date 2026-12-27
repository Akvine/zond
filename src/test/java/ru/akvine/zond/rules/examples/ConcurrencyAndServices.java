package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.members;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;

public final class ConcurrencyAndServices {
    private ConcurrencyAndServices() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                members(35,
                        "public static Map<String, Long> counters = new HashMap<>();",
                        "public static final Map<String, Long> COUNTERS = new HashMap<>();"),
                method(36, "void show(long bytes)", "System.err.println(bytes);", "logger.debug(\"bytes={}\", bytes);"),
                method(37, "void cancel()", "System.exit(2);", "throw new IllegalStateException();"),
                change(38, """
                        class Flyer {
                            private int tax;
                            public int price(int units) { return units * rate(); }
                            private int rate() { return 12; }
                        }
                        """,
                        "return 12;", "return 12 + tax;"),
                method(39,
                        "String joined(List<String> codes)",
                        "String result = \"\"; for (String code : codes) { result += code; } return result;",
                        "return String.join(\"\", codes);"),
                members(40,
                        "public int pack(int count) { return count * 137; }",
                        """
                        private static final int CAPACITY = 137;
                        public int pack(int count) { return count * CAPACITY; }
                        """),
                change(41, """
                        class Metrics {
                            // TODO distinguish retry counters
                            public long total() { return attempts; }
                        }
                        """,
                        "TODO distinguish retry counters", "Includes retries"),
                members(42, "public void get_count() { refresh(); }", "public void getCount() { refresh(); }"),
                members(43,
                        "public Example() { listeners.register(this); }",
                        "public void start() { listeners.register(this); }"),
                method(44,
                        "void update(Semaphore slots, ExecutorService workers) throws Exception",
                        "slots.acquire(); try { workers.submit(this::sync); } finally { slots.release(); }",
                        "slots.acquire(); try { sync(); } finally { slots.release(); }"),
                method(45,
                        "void waitForItem(Condition available) throws InterruptedException",
                        "if (empty()) { available.await(); }", "while (empty()) { available.await(); }"),
                method(46,
                        "boolean ready(CountDownLatch signal) throws InterruptedException",
                        "signal.await(); return true;", "return signal.await(5, TimeUnit.SECONDS);"),
                method(47,
                        "void queue(ExecutorService pool, Runnable job)",
                        "pool.submit(job);", "pending.add(pool.submit(job));"),
                method(48,
                        "void start(ConcurrentHashMap<String, Job> tasks, String id, Job task)",
                        "if (tasks.putIfAbsent(id, task) == null) { task.run(); }", "tasks.putIfAbsent(id, task);"),
                method(49,
                        "Map<Integer, Event> index(List<Event> events)",
                        "return events.stream().collect(Collectors.toMap(Event::getDay, e -> e));",
                        "return events.stream().collect(Collectors.toMap(Event::getDay, e -> e, (a, b) -> b));"),
                method(50,
                        "void read(List<Path> files)",
                        "files.parallelStream().forEach(p -> Files.readAllBytes(p));",
                        "files.stream().forEach(p -> Files.readAllBytes(p));"),
                method(51,
                        "List<Item> prepare(List<Item> items)",
                        "return items.stream().peek(x -> x.setReady(true)).toList();",
                        "items.forEach(x -> x.setReady(true)); return items;"),
                method(52,
                        "List<Long> sequence()",
                        "return Stream.iterate(0L, i -> i + 1).toList();",
                        "return Stream.iterate(0L, i -> i + 1).limit(32).toList();"),
                method(53,
                        "List<Integer> expand(List<Integer> seeds)",
                        "return seeds.stream().flatMap(i -> Stream.generate(() -> i)).toList();",
                        "return seeds.stream().flatMap(i -> Stream.generate(() -> i).limit(2)).toList();"),
                change(54,
                        "@Service class Reports { @Async public void send() { write(); } }",
                        "@Async", "@Async(\"reports\")"),
                change(55, """
                        @Service class Tickets { @Lazy @Autowired private Delivery delivery; }
                        @Service class Delivery { @Autowired private Tickets tickets; }
                        """,
                        "@Autowired private Tickets tickets;", "@Autowired private Clock clock;"),
                change(56, """
                        @Service class Dictionary {
                            private Dictionary delegate;
                            public String byName(String name) { return this.lookup(name); }
                            @Cacheable("entries") public String lookup(String name) { return store.read(name); }
                        }
                        """,
                        "this.lookup", "delegate.lookup"),
                change(57, """
                        @Service class Checkout {
                            private RestTemplate client;
                            @Transactional public String stage() { return client.getForObject(url, String.class); }
                        }
                        """,
                        "@Transactional ", ""),
                change(58, """
                        @Service class Import {
                            @Transactional public byte[] snapshot(Path file) throws IOException { return Files.readAllBytes(file); }
                        }
                        """,
                        "@Transactional ", ""),
                members(59,
                        "@Transactional public final void run() { save(); }",
                        "@Transactional public void run() { save(); }"),
                change(60, """
                        @Service class Mailer {
                            private Mailer worker;
                            public void start() { this.send(); }
                            @Retryable public void send() { deliver(); }
                        }
                        """,
                        "this.send", "worker.send"),
                change(61, """
                        @Service class LookupService {}
                        @Component class Reader { private final LookupService lookup = new LookupService(); }
                        """,
                        "private final LookupService lookup = new LookupService();",
                        "@Autowired private LookupService lookup;"),
                change(62, """
                        @Repository class SearchRepository {}
                        @Service class Search { private final SearchRepository db = new SearchRepository(); }
                        """,
                        "private final SearchRepository db = new SearchRepository();",
                        "@Autowired private SearchRepository db;"),
                change(63, """
                        @Service class History {
                            private EventRepository repository;
                            public void refresh(List<Event> events) { for (Event event : events) { repository.save(event); } }
                        }
                        """,
                        "for (Event event : events) { repository.save(event); }", "repository.saveAll(events);"),
                change(64, """
                        @Component class Cleanup {
                            @Scheduled(cron = "0 * * * * *") public void clear() { history.deleteAll(); }
                        }
                        """,
                        "@Scheduled", "@SchedulerLock(name = \"cleanup\") @Scheduled"),
                members(65,
                        "@Async public void runJob() { work(); }",
                        "@Async public CompletableFuture<Void> runJob() { work(); return CompletableFuture.completedFuture(null); }"),
                method(66,
                        "String first(List<String> names)",
                        "return names.get(0);", "return names.isEmpty() ? \"\" : names.get(0);"),
                method(67,
                        "String pick(Iterator<String> names)",
                        "return names.next();", "return names.hasNext() ? names.next() : \"\";"),
                method(68,
                        "void append(String[] names)",
                        "List<String> all = Arrays.asList(names); all.add(\"x\");",
                        "List<String> all = new ArrayList<>(Arrays.asList(names)); all.add(\"x\");"),
                method(69,
                        "void append()",
                        "List<String> all = List.of(\"x\"); all.add(\"z\");",
                        "List<String> all = new ArrayList<>(List.of(\"x\")); all.add(\"z\");"),
                method(70,
                        "void apply(LinkedList<Task> tasks)",
                        "for (int i = 0; i < tasks.size(); i++) { tasks.get(i).run(); }",
                        "for (Task task : tasks) { task.run(); }"),
                method(71,
                        "int overlap(List<Long> left, List<Long> right)",
                        "int n = 0; for (Long key : left) { if (right.contains(key)) { n++; } } return n;",
                        """
                        Set<Long> index = new HashSet<>(right);
                        int n = 0; for (Long key : left) { if (index.contains(key)) { n++; } } return n;
                        """),
                method(72,
                        "boolean any(List<Price> rows)",
                        "return rows.stream().filter(Price::free).count() > 0;",
                        "return rows.stream().anyMatch(Price::free);"));
    }
}
