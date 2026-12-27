package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.members;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class JavaAndSpringContracts {
    private JavaAndSpringContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(117,
                        "void apply(int choice)",
                        "switch (choice) { case 1: debit(); case 2: finish(); break; default: stop(); }",
                        "switch (choice) { case 1: debit(); break; case 2: finish(); break; default: stop(); }"),
                method(118,
                        "void apply(boolean pending)",
                        """
                        if (pending)
                            refresh();
                            deliver();
                        """,
                        """
                        if (pending) {
                            refresh();
                            deliver();
                        }
                        """),
                method(119, "void record(boolean valid)", "if (false) { collect(); }", "if (valid) { collect(); }"),
                method(120,
                        "void apply(int choice)",
                        "switch (choice) { case 1: debit(); break; case 2: finish(); break; }",
                        "switch (choice) { case 1: debit(); break; case 2: finish(); break; default: stop(); }"),
                file(121,
                        "src/main/java/shop/Invoice.java",
                        "package shop; public class Receipt {}", "package shop; public class Invoice {}"),
                file(122,
                        "src/main/java/shop/domain/Invoice.java",
                        "package shop.util; public class Invoice {}", "package shop.domain; public class Invoice {}"),
                change(123,
                        "@Service class Catalog { @Cacheable(\"products\") private String label(long id) { return read(id); } }",
                        "private String", "public String"),
                members(124,
                        "@Scheduled(fixedRate = 1000) public void sync(int partition) { drain(); }",
                        "@Scheduled(fixedRate = 1000) public void sync() { drain(); }"),
                members(125,
                        "@Async public Long next() { return nextId(); }",
                        "@Async public Future<Long> next() { return CompletableFuture.completedFuture(nextId()); }"),
                method(126,
                        "void waitForWorker(Thread worker)",
                        "try { worker.join(); } catch (InterruptedException stopped) { log.warn(\"stopped\", stopped); }",
                        "try { worker.join(); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }"),
                change(127, """
                        class Bins {
                            private final String lock = "bins";
                            public void add() { synchronized (lock) { push(); } }
                        }
                        """,
                        "String lock = \"bins\"", "Object lock = new Object()"),
                change(128, """
                        class Counts {
                            private volatile long count;
                            public void next() { count++; }
                        }
                        """,
                        "public void next()", "public synchronized void next()"),
                method(129,
                        "DateTimeFormatter parser()",
                        "return DateTimeFormatter.ofPattern(\"YYYY-MM-dd\");",
                        "return DateTimeFormatter.ofPattern(\"uuuu-MM-dd\");"),
                members(130, "private Optional<String> company;", "private String company;"),
                method(131,
                        "Long get(Optional<Long> cached)",
                        "return cached.orElse(query());", "return cached.orElseGet(this::query);"),
                method(132,
                        "Optional<String> get(Map<String, String> labels, String key)",
                        "return Optional.of(labels.get(key));", "return Optional.ofNullable(labels.get(key));"),
                method(133, "boolean matches(byte[] a, byte[] b)", "return a.equals(b);", "return Arrays.equals(a,b);"),
                method(134,
                        "List<?> items(int[] ids)",
                        "return Arrays.asList(ids);", "return Arrays.stream(ids).boxed().toList();"),
                change(135, """
                        class Tag { @NotBlank String caption; }
                        @RestController class Topics {
                            @PostMapping("/tag") public void create(@RequestBody Tag tag) { store(tag); }
                        }
                        """,
                        "@RequestBody", "@Valid @RequestBody"),
                new RuleExample(136,
                        Map.of("src/main/java/shop/App.java", "@Component class App { @Value(\"${items.limit}\") int limit; }", "src/main/resources/application.properties", "items.timeout=1s", "src/main/resources/application-local.yml", """
                        items:
                          limit: 50
                        """),
                        Map.of("src/main/java/shop/App.java", "@Component class App { @Value(\"${items.limit}\") int limit; }", "src/main/resources/application.properties", """
                        items.timeout=1s
                        items.limit=50
                        """, "src/main/resources/application-local.yml", """
                        items:
                          limit: 50
                        """)),
                method(137,
                        "int generateOtp()",
                        "return new Random().nextInt(1000000);", "return new SecureRandom().nextInt(1000000);"),
                change(138,
                        "class ProcessExample { public void preview(@RequestParam String label) throws Exception { Runtime.getRuntime().exec(\"echo \" + label); } }",
                        "Runtime.getRuntime().exec(\"echo \" + label);", "output.write(label);"),
                method(139,
                        "Object decode(InputStream stream) throws Exception",
                        "try (ObjectInputStream input = new ObjectInputStream(stream)) { return input.readObject(); }",
                        "return parser.readValue(stream, CatalogEntry.class);"),
                members(140, """
                        private final HostnameVerifier verifier = (host, session) -> true;
                        public void apply(HttpsURLConnection channel) { channel.setHostnameVerifier(verifier); }
                        """,
                        """
                        private final HostnameVerifier verifier = HttpsURLConnection.getDefaultHostnameVerifier();
                        public void apply(HttpsURLConnection channel) { channel.setHostnameVerifier(verifier); }
                        """),
                file(141,
                        "src/test/java/shop/RulesTest.java",
                        "class RulesTest { @Test public void totals() { sum(1, 2); } }",
                        "class RulesTest { @Test public void totals() { assertEquals(3, sum(1, 2)); } }"),
                file(142,
                        "src/test/java/shop/RulesTest.java",
                        "class RulesTest { @Test @Disabled public void totals() { assertTrue(ready()); } }",
                        "class RulesTest { @Test @Disabled(\"Waiting for fixture import\") public void totals() { assertTrue(ready()); } }"),
                file(143,
                        "src/test/java/shop/RulesTest.java",
                        "class RulesTest { @Test public void waits() throws Exception { Thread.sleep(25L); assertTrue(ready()); } }",
                        "class RulesTest { @Test public void waits() { assertTrue(completed.join()); } }"),
                members(144, methods(34), methods(21)),
                change(145, """
                        @Service @RequiredArgsConstructor class Planner {
                            private final Catalog catalog;
                            private final Orders orders;
                            private final Cards cards;
                            private final Sales sales;
                            private final Rates rates;
                            private final Taxes taxes;
                            private final PriceRules prices;
                            private final Mail mail;
                            private final Labels labels;
                        }
                        """,
                        """
                        private final Mail mail;
                            private final Labels labels;
                        """,
                        ""),
                members(146,
                        "public void assign(Task task, boolean force) { if (force) { override(task); } else { apply(task); } }",
                        "public void assign(Task task, Mode mode) { mode.assign(task); }"),
                change(147, """
                        @Service class Tariffs { @Autowired private Currency currency; }
                        @Service class Currency { @Autowired private Tariffs tariffs; }
                        """,
                        "private Tariffs tariffs;", "private Rates rates;"),
                change(148, """
                        @Entity class Price { @Id private Long id; }
                        @RestController class Pricing {
                            @GetMapping("/price") public Price get() { return latest(); }
                        }
                        """,
                        "public Price get() { return latest(); }", "public PriceDto get() { return toDto(latest()); }"),
                method(149,
                        "Cipher codec() throws Exception",
                        "return Cipher.getInstance(\"AES/ECB/PKCS5Padding\");",
                        "return Cipher.getInstance(\"AES/GCM/NoPadding\");"),
                method(150,
                        "Document read(InputStream data) throws Exception",
                        "DocumentBuilderFactory f = DocumentBuilderFactory.newInstance(); return f.newDocumentBuilder().parse(data);",
                        """
                        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
                        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                        return f.newDocumentBuilder().parse(data);
                        """),
                change(151, """
                        @RestController class Sample {
                            @GetMapping("/size") public long size(@RequestParam String name) throws IOException {
                                return Files.size(Paths.get("reports", name));
                            }
                        }
                        """,
                        "Paths.get(\"reports\", name)", "Paths.get(\"reports\", \"total.csv\")"),
                change(152,
                        "@Controller class Page { @GetMapping public String go(@RequestParam String target) { return \"redirect:\" + target; } }",
                        "\"redirect:\" + target", "\"redirect:/index\""),
                change(153,
                        "@RestControllerAdvice class Errors { @ExceptionHandler(Exception.class) public String handle(Exception ex) { return ex.getMessage(); } }",
                        "ex.getMessage()", "\"Request failed\""),
                change(154, """
                        class Settings {
                            private String password;
                            @Override public String toString() { return "Settings: " + password; }
                        }
                        """,
                        "\"Settings: \" + password", "\"Settings\""),
                method(155,
                        "void notice(String password)",
                        "log.info(\"Input: {}\", password);", "log.info(\"Input changed\");"));
    }

    private static String methods(int count) {
        StringBuilder code = new StringBuilder();
        for (int i = 1; i <= count; i++) {
            code.append("public int metric").append(i).append("() { return ").append(i).append("; }\n");
        }
        return code.toString();
    }
}
