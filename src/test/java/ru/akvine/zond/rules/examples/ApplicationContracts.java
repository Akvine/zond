package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class ApplicationContracts {
    private ApplicationContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(189,
                        "class Notice { private static final Logger log = LoggerFactory.getLogger(Other.class); }",
                        "Other.class", "Notice.class"),
                method(190,
                        "void apply(boolean open)",
                        "if (!open) { throw new RuntimeException(\"closed\"); }",
                        "if (!open) { throw new ClosedPeriodException(); }"),
                method(191,
                        "void save() throws IOException",
                        "try { write(); } catch (IOException e) { log.error(\"write\", e); throw e; }", "write();"),
                method(192,
                        "String tag(String text)",
                        "String normalized = text.trim(); return text;",
                        "String normalized = text.trim(); return normalized;"),
                method(193,
                        "int compute(int flags)",
                        """
                        if (flags == 0) { return 5; }
                        if (flags == 1) { return 6; }
                        if (flags == 2) { return 7; }
                        if (flags == 3) { return 8; }
                        if (flags == 4) { return 9; }
                        if (flags == 5) { return 10; }
                        if (flags == 6) { return 11; }
                        if (flags == 7) { return 12; }
                        if (flags == 8) { return 13; }
                        if (flags == 9) { return 14; }
                        if (flags == 10) { return 15; }
                        return -1;
                        """,
                        "return flags >= 0 && flags <= 10 ? flags + 5 : -1;"),
                change(194, """
                        class Archive {
                            public void run() {
                                // List<Item> old = storage.findAll();
                                // archive.addAll(old);
                                // storage.clear();
                                transfer();
                            }
                        }
                        """,
                        """
                        // List<Item> old = storage.findAll();
                                // archive.addAll(old);
                                // storage.clear();
                        """,
                        "// Transfer includes earlier versions."),
                method(195,
                        "void configure()",
                        """
                        register("monthly delivery");
                        label("monthly delivery");
                        send("monthly delivery");
                        """,
                        """
                        String channel = "monthly delivery";
                        register(channel);
                        label(channel);
                        send(channel);
                        """),
                method(196,
                        "boolean open(long time)",
                        "if (time >= start) { return true; } else { return false; }", "return time >= start;"),
                file(197,
                        "src/test/java/shop/CartTest.java",
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { assertThat(order.total()); } }
                        """,
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { assertThat(order.total()).isPositive(); } }
                        """),
                file(198,
                        "src/test/java/shop/CartTest.java",
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { assertTrue(expected.equals(total)); } }
                        """,
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { assertEquals(expected, total); } }
                        """),
                file(199,
                        "src/test/java/shop/CartTest.java",
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { try { combine(); fail("expected failure"); } catch (BadOrder failure) { assertNotNull(failure); } } }
                        """,
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { assertThrows(BadOrder.class, this::combine); } }
                        """),
                file(200,
                        "src/main/resources/application.properties",
                        "spring.jpa.hibernate.ddl-auto=create-drop", "spring.jpa.hibernate.ddl-auto=validate"),
                file(201,
                        "src/main/resources/application.properties",
                        "spring.jpa.open-in-view=true", "spring.jpa.open-in-view=false"),
                file(202,
                        "src/main/resources/application.properties",
                        "management.endpoints.web.exposure.include=*", "management.endpoints.web.exposure.include=health"),
                file(203,
                        "src/main/resources/application.properties",
                        "server.error.include-stacktrace=always", "server.error.include-stacktrace=never"),
                file(204,
                        "src/main/resources/application.properties",
                        "spring.datasource.password=fixture-string-841", "spring.datasource.password=${DB_PASSWORD}"),
                new RuleExample(205,
                        Map.of("src/main/java/shop/Tracker.java", "package shop; public class Tracker { public int step() { return 1; } public void compact() {} }", "src/main/java/shop/Server.java", "package shop; public class Server { public static void main(String[] args) { Tracker t = new Tracker(); t.step(); } }"),
                        Map.of("src/main/java/shop/Tracker.java", "package shop; public class Tracker { public int step() { return 1; } public void compact() {} }", "src/main/java/shop/Server.java", "package shop; public class Server { public static void main(String[] args) { Tracker t = new Tracker(); t.step(); t.compact(); } }")),
                new RuleExample(206,
                        Map.of("src/main/java/shop/OldWidget.java", "package shop; class OldWidget { private String name; }", "src/main/java/shop/Screen.java", "package shop; public class Screen { public static void main(String[] args) { show(); } }"),
                        Map.of("src/main/java/shop/OldWidget.java", "package shop; class OldWidget { private String name; }", "src/main/java/shop/Screen.java", "package shop; public class Screen { public static void main(String[] args) { show(new OldWidget()); } }")),
                change(207, """
                        @RestController class Sample {
                            private RestTemplate client;
                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                client.getForObject(text, String.class);
                            }
                        }
                        """,
                        "client.getForObject(text, String.class);", "client.getForObject(fixedEndpoint, String.class);"),
                change(208, """
                        @RestController class Sample {

                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                log.info("search {}", text);
                            }
                        }
                        """,
                        "log.info(\"search {}\", text);", "log.info(\"search length {}\", text.length());"),
                change(209, """
                        @RestController class Sample {

                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                Pattern.compile(text);
                            }
                        }
                        """,
                        "Pattern.compile(text);", "Pattern.compile(Pattern.quote(text));"),
                change(210, """
                        @RestController class Sample {

                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                Class.forName(text);
                            }
                        }
                        """,
                        "Class.forName(text);", "Class.forName(\"java.lang.String\");"),
                change(211, """
                        @RestController class Sample {
                            private SpelExpressionParser parser;
                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                parser.parseExpression(text);
                            }
                        }
                        """,
                        "parser.parseExpression(text);", "parser.parseExpression(\"1+2\");"),
                change(212, """
                        @RestController class Sample {

                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                response.getWriter().write(text);
                            }
                        }
                        """,
                        "response.getWriter().write(text);", "response.getWriter().write(HtmlUtils.htmlEscape(text));"),
                change(213, """
                        @Service class Posting {
                            private LedgerRepository ledger;
                            private AuditRepository audit;
                            public void save(Invoice row) { ledger.save(row); audit.save(history(row)); }
                        }
                        """,
                        "public void save", "@Transactional public void save"),
                change(214, """
                        @Service class RowWriter {
                            @Transactional(propagation = Propagation.REQUIRES_NEW) public void save(Row row) { persist(row); }
                        }
                        @Service class ImportService {
                            private RowWriter writer;
                            public void apply(List<Row> rows) { for (Row row : rows) { writer.save(row); } }
                        }
                        """,
                        "REQUIRES_NEW", "REQUIRED"),
                new RuleExample(216,
                        Map.of("src/main/java/shop/bill/Invoice.java", "package shop.bill; import shop.stock.Item; public class Invoice { private Item line; }", "src/main/java/shop/stock/Item.java", "package shop.stock; import shop.bill.Invoice; public class Item { private Invoice recent; }"),
                        Map.of("src/main/java/shop/bill/Invoice.java", "package shop.bill; import shop.stock.Item; public class Invoice { private Item line; }", "src/main/java/shop/stock/Item.java", "package shop.stock; public class Item { private String title; }")),
                change(217, """
                        @RestController class PriceController {}
                        @Service class PriceService { @Autowired private PriceController controller; }
                        """,
                        "PriceController controller;", "PriceRepository prices;"),
                change(218, """
                        @RestController @RequestMapping("/stats") class Report {
                            @GetMapping("/total") public long count() { return countAll(); }
                            @GetMapping("/total") public int size() { return pageSize(); }
                        }
                        """,
                        "\"/total\") public int", "\"/size\") public int"),
                change(219, """
                        @SpringBootApplication class App { public static void main(String[] args) { SpringApplication.run(App.class, args); } }
                        @Component class Rollup { @Scheduled(fixedDelay = 3000) public void run() { count(); } }
                        """,
                        "@SpringBootApplication", "@SpringBootApplication @EnableScheduling"),
                method(220,
                        "int length(Map<Integer, String> labels, int id)",
                        "String value = labels.get(id); return value.length();",
                        "String value = labels.get(id); return value == null ? 0 : value.length();"),
                method(221,
                        "void start(Boolean enabled)",
                        "if (enabled) { run(); }", "if (Boolean.TRUE.equals(enabled)) { run(); }"),
                method(222,
                        "int count(Object value)",
                        "return ((List<?>) value).size();", "return value instanceof List<?> list ? list.size() : 0;"),
                method(223,
                        "String city(String address)",
                        "String[] pieces = address.split(\",\"); return pieces[1];",
                        "String[] pieces = address.split(\",\"); return pieces.length >= 2 ? pieces[1] : \"\";"),
                method(224,
                        "int mean(List<Row> rows, int total)",
                        "return total / rows.size();", "if (rows.isEmpty()) { return 0; } return total / rows.size();"),
                change(225,
                        "@Service class Grid { @Value(\"${app.rows:10}\") private static int rows; }",
                        "static int", "int"),
                change(226,
                        "@RestController class Days { @GetMapping(\"/{date}\") public String get(@PathVariable(\"day\") String day) { return day; } }",
                        "(\"day\")", "(\"date\")"),
                change(227,
                        "@RestController class Sales { @RequestMapping(\"/sales\") public String list() { return render(); } }",
                        "@RequestMapping", "@GetMapping"));
    }
}
