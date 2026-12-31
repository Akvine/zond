package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.members;
import static ru.akvine.zond.rules.examples.RuleExample.method;
import static ru.akvine.zond.rules.examples.RuleExample.pair;

import java.util.List;
import java.util.Map;

public final class CollectionsAndDatabaseCost {
    private CollectionsAndDatabaseCost() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(486,
                        "Map<String, Long> index(List<Item> items)",
                        "return items.stream().collect(Collectors.toMap(Item::code, i -> null));",
                        "return items.stream().collect(Collectors.toMap(Item::code, Item::id));"),
                change(487, """
                        class Key { private final int x; public Key(int x) { this.x = x; } }
                        class Index { private Map<Key, String> labels = new HashMap<>(); public String get(int x) { return labels.get(new Key(x)); } }
                        """,
                        "class Key { private final int x; public Key(int x) { this.x = x; } }", "record Key(int x) {}"),
                method(488,
                        "List<Item> snapshot(List<Item> input)",
                        "List<Item> copy = Collections.unmodifiableList(input); input.clear(); return copy;",
                        "List<Item> copy = List.copyOf(input); input.clear(); return copy;"),
                pair(489, "record Token(byte[] value) {}", "record Token(List<Byte> value) {}"),
                change(490,
                        "@Service class Report { @Async public void send() { deliver(SecurityContextHolder.getContext().getAuthentication()); } }",
                        "public void send() { deliver(SecurityContextHolder.getContext().getAuthentication()); }",
                        "public void send(Authentication current) { deliver(current); }"),
                method(491,
                        "String ensure(Map<String, String> map, String key)",
                        "return map.computeIfAbsent(key, k -> { map.put(\"last\", k); return read(k); });",
                        "return map.computeIfAbsent(key, this::read);"),
                method(492,
                        "boolean advance(AtomicReference<Integer> value, int expected)",
                        "return value.compareAndSet(expected, expected + 1);",
                        "Integer actual = value.get(); return actual == expected && value.compareAndSet(actual, expected + 1);"),
                method(493,
                        "ExecutorService pool()",
                        "return Executors.newFixedThreadPool(40, Thread.ofVirtual().factory());",
                        "return Executors.newVirtualThreadPerTaskExecutor();"),
                change(494,
                        "@RestController class Users { UserRepository users; @PostMapping(\"/all\") public List<User> all(@RequestBody List<Long> ids) { return users.findAllById(ids); } }",
                        "@RequestBody List", "@RequestBody @Size(max=200) List"),
                members(495,
                        "private static final int PORT = Integer.parseInt(System.getenv(\"PORT\"));",
                        "private final int port = Integer.parseInt(System.getenv(\"PORT\"));"),
                method(496,
                        "int percent(int done, int total)",
                        "return done / total * 100;", "return (int) (done * 100L / total);"),
                method(497,
                        "void greet(String name)",
                        "throw new IllegalArgumentException(\"Invalid name %s\" + name);",
                        "throw new IllegalArgumentException(String.format(\"Invalid name %s\", name));"),
                method(498,
                        "long cents(double amount)",
                        "return (long) (amount * 100);", "return Math.round(amount * 100);"),
                method(499,
                        "String price(long cents)",
                        "return (cents / 100) + \".\" + (cents % 100);",
                        "return String.format(\"%d.%02d\", cents / 100, cents % 100);"),
                members(500, "private final String prefix = \"A\";", "private static final String prefix = \"A\";"),
                new RuleExample(501,
                        Map.of("sample.hprof", "sample", ".gitignore", "*.log"),
                        Map.of("sample.hprof", "sample", ".gitignore", "*.hprof")),
                method(502,
                        "double norm(double n)",
                        "return Math.pow(n, 5) / (Math.pow(n, 5) + 1);",
                        "double scaled = Math.pow(n, 5); return scaled / (scaled + 1);"),
                members(503,
                        "public boolean matches(String text) { return Pattern.compile(\"[a-z]+\").matcher(text).matches(); }",
                        "private static final Pattern CODE = Pattern.compile(\"[a-z]+\"); public boolean matches(String text) { return CODE.matcher(text).matches(); }"),
                method(504,
                        "boolean registered(UserRepository users, String email)",
                        "return users.countByEmail(email) > 0;", "return users.existsByEmail(email);"),
                change(505, """
                        interface UserRepository extends JpaRepository<User, Long> { Page<User> findByCity(String city, Pageable page); }
                        class Service { UserRepository users; public List<User> search(Pageable page) { return users.findByCity("Omsk", page).getContent(); } }
                        """,
                        "Page<User> findByCity", "Slice<User> findByCity"),
                method(506,
                        "long total(List<String> users)",
                        "return users.stream().filter(s -> !s.isEmpty()).sorted().count();",
                        "return users.stream().filter(s -> !s.isEmpty()).count();"),
                change(507,
                        "@Entity class User { @Id @GeneratedValue(generator=\"uid\") @SequenceGenerator(name=\"uid\", sequenceName=\"user_id\", allocationSize=1) Long id; }",
                        "allocationSize=1", "allocationSize=50"),
                method(508,
                        "int total(List<Row> rows)",
                        "return rows.stream().filter(Row::active).toList().size();",
                        "return Math.toIntExact(rows.stream().filter(Row::active).count());"),
                change(509, """
                        @Entity @Data class Invoice { @Id Long id; @ManyToOne(fetch=FetchType.LAZY) Client client; }
                        @Entity @Data class Client { @Id Long id; String name; }
                        interface InvoiceRepository extends JpaRepository<Invoice, Long> { List<Invoice> findAll(); }
                        @Service class Export { InvoiceRepository invoices; public List<String> names() { return invoices.findAll().stream().map(i -> i.getClient().getName()).toList(); } }
                        """,
                        "List<Invoice> findAll()", "@EntityGraph(attributePaths=\"client\") List<Invoice> findAll()"),
                method(510,
                        "String row(File source) throws IOException",
                        "try (DataInputStream in = new DataInputStream(new FileInputStream(source))) { return in.readUTF(); }",
                        "try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(source)))) { return in.readUTF(); }"),
                method(511,
                        "void copy(Path file, OutputStream out) throws IOException",
                        "try (InputStream in = new FileInputStream(file.toFile())) { int b; while ((b = in.read()) != -1) { out.write(b); } }",
                        "Files.copy(file, out);"),
                method(512,
                        "void check(UserRepository users, long id)",
                        "if (users.findById(id).isPresent()) { display(users.findById(id).get()); }",
                        "users.findById(id).ifPresent(this::display);"),
                change(513, """
                        @Entity @Data class Invoice { @Id Long id; @ManyToOne(fetch=FetchType.LAZY) Client client; }
                        @Entity @Data class Client { @Id Long id; String name; }
                        interface InvoiceRepository extends JpaRepository<Invoice, Long> { @Query("select i from Invoice i left join i.client c order by c.name") Page<Invoice> byClient(Pageable page); }
                        """,
                        "@Query(\"", "@Query(countQuery=\"select count(i) from Invoice i\", value=\""),
                method(514,
                        "List<Long> all(UserRepository users)",
                        "return users.findAll().stream().map(User::getId).toList();", "return users.findAllIds();"),
                method(515,
                        "Order load(ExecutorService pool) throws Exception",
                        "Future<Order> task = pool.submit(this::fetch); return task.get();", "return fetch();"),
                method(516,
                        "List<User> head(UserRepository users)",
                        "return users.findAll().stream().limit(50).toList();", "return users.findFirst50ByOrderById();"),
                change(517,
                        "@Service class Mail { @Transactional public void send() throws InterruptedException { repository.save(message); Thread.sleep(1000); } }",
                        "Thread.sleep(1000);", ""),
                change(518,
                        "class Filter { public boolean keep(String text) { return text.matches(\"[A-Z]+\"); } public void select(List<String> users) { for (String user : users) { if (keep(user)) { save(user); } } } }",
                        "public boolean keep(String text) { return text.matches(\"[A-Z]+\"); }",
                        "private static final Pattern NAME = Pattern.compile(\"[A-Z]+\"); public boolean keep(String text) { return NAME.matcher(text).matches(); }"),
                method(519,
                        "long now()",
                        "return Calendar.getInstance().getTimeInMillis();", "return System.currentTimeMillis();"),
                method(520,
                        "void collect(CopyOnWriteArrayList<String> data, List<String> items)",
                        "for (String item : items) { data.add(item); }", "data.addAll(items);"),
                method(521,
                        "void parse(List<String> codes)",
                        "for (String code : codes) { try { store(Integer.parseInt(code)); } catch (NumberFormatException ignored) { continue; } }",
                        "for (String code : codes) { if (isInt(code)) { store(Integer.parseInt(code)); } }"),
                method(522,
                        "List<String> names(List<String> all)",
                        "return all.stream().sorted().filter(s -> !s.isEmpty()).toList();",
                        "return all.stream().filter(s -> !s.isEmpty()).sorted().toList();"));
    }
}
