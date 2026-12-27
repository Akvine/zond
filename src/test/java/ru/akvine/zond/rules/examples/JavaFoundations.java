package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.members;
import static ru.akvine.zond.rules.examples.RuleExample.method;
import static ru.akvine.zond.rules.examples.RuleExample.pair;

import java.util.List;

public final class JavaFoundations {
    private JavaFoundations() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(1, """
                        @Service class Journal {
                            @Transactional private void archive() { entries.deleteAll(); }
                        }
                        """,
                        "private", "public"),
                change(2, """
                        @Service class Indexer {
                            private Indexer proxy;
                            public void refresh() { this.rebuild(); }
                            @Transactional public void rebuild() { rows.save(current); }
                        }
                        """,
                        "this.rebuild()", "proxy.rebuild()"),
                change(3, """
                        @Service class Exporter {
                            @Transactional public void export() throws IOException {
                                orders.save(order);
                                throw new IOException("closed");
                            }
                        }
                        """,
                        "@Transactional", "@Transactional(rollbackFor = IOException.class)"),
                change(4, """
                        @Component class Tick {
                            @Autowired private static Clock clock;
                        }
                        """,
                        "static Clock", "Clock"),
                change(5,
                        "@RestController @Transactional class Periods { public int size() { return 2; } }",
                        "@RestController", "@Service"),
                pair(6,
                        "@Service class Rates { @Autowired private Clock clock; }",
                        """
                        @Service class Rates {
                            private final Clock clock;
                            public Rates(Clock clock) { this.clock = clock; }
                        }
                        """),
                change(7, """
                        @Service class TicketBook {
                            private int issued;
                            public int next() { return ++issued; }
                        }
                        """,
                        "public int next", "public synchronized int next"),
                change(8, """
                        @Service class LedgerService {
                            private OrderRepository repository;
                            @Transactional(readOnly = true) public void insert(Order order) { repository.save(order); }
                        }
                        """,
                        "readOnly = true", "readOnly = false"),
                members(9,
                        "private static final SimpleDateFormat FORMAT = new SimpleDateFormat(\"HH:mm\");",
                        "private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern(\"HH:mm\");"),
                members(10,
                        "public LocalDateTime createdAt() { return LocalDateTime.now(); }",
                        "public Instant createdAt() { return Instant.now(); }"),
                method(11,
                        "int elapsed(LocalDate start, LocalDate stop)",
                        "return Period.between(start, stop).getDays();",
                        "return Math.toIntExact(ChronoUnit.DAYS.between(start, stop));"),
                method(12,
                        "Instant renew(Instant start)",
                        "return start.plus(Duration.ofDays(365));",
                        "return start.atZone(ZoneOffset.UTC).plusYears(1).toInstant();"),
                method(13,
                        "DateTimeFormatter labels()",
                        "return DateTimeFormatter.ofPattern(\"dd MMMM yyyy\");",
                        "return DateTimeFormatter.ofPattern(\"dd MMMM yyyy\", Locale.ITALY);"),
                method(14, "boolean matches(UUID a, UUID b)", "return a == b;", "return Objects.equals(a, b);"),
                change(15, """
                        final class Label {
                            private int id;
                            @Override public boolean equals(Object other) { return other instanceof Label l && l.id == id; }
                        }
                        """,
                        "private int id;", "private int id; @Override public int hashCode() { return id; }"),
                method(16,
                        "int flush()",
                        "try { return send(); } finally { return 0; }", "try { return send(); } finally { close(); }"),
                method(17,
                        "long count(Path path) throws IOException",
                        "Stream<String> lines = Files.lines(path); return lines.count();",
                        "try (Stream<String> lines = Files.lines(path)) { return lines.count(); }"),
                change(18, """
                        @RestController class Search {
                            private JdbcTemplate jdbc;
                            @GetMapping("/list") public Object list(@RequestParam String code) {
                                return jdbc.queryForList("select id from catalog where code='" + code + "'");
                            }
                        }
                        """,
                        "code='\" + code + \"'\"", "code=?\", code"),
                members(19,
                        "private final String password = \"local-example-pass-35\";",
                        "private final String password = System.getenv(\"APP_PASSWORD\");"),
                change(20, """
                        class Pool {
                            private static Pool instance;
                            public static Pool current() {
                                if (instance == null) {
                                    synchronized (Pool.class) {
                                        if (instance == null) { instance = new Pool(); }
                                    }
                                }
                                return instance;
                            }
                        }
                        """,
                        "static Pool instance", "static volatile Pool instance"),
                method(21,
                        "void prune(List<Long> keys)",
                        "for (Long key : keys) { if (key < 0) { keys.remove(key); } }", "keys.removeIf(key -> key < 0);"),
                method(22,
                        "void load()",
                        "try { open(); } catch (IOException failure) {}",
                        "try { open(); } catch (IOException failure) { throw new UncheckedIOException(failure); }"),
                method(23,
                        "void save()",
                        "try { write(); } catch (Throwable problem) { log.error(\"write\"); }",
                        "try { write(); } catch (IOException problem) { log.error(\"write\", problem); }"),
                method(24, "String label(Optional<String> item)", "return item.get();", "return item.orElse(\"n/a\");"),
                method(25, "String label(String text)", "text.strip(); return text;", "return text.strip();"),
                method(26,
                        "BigDecimal rate(double tax)",
                        "return new BigDecimal(tax);", "return BigDecimal.valueOf(tax);"),
                method(27, "boolean absent(double x)", "return x == Double.NaN;", "return Double.isNaN(x);"),
                method(28, "double ratio(int count, int size)", "return count / size;", "return (double) count / size;"),
                method(29, "long cents(int amount)", "return amount * 100;", "return amount * 100L;"),
                change(30, """
                        class Offer implements Comparable<Offer> {
                            private int price;
                            public int compareTo(Offer other) { return price - other.price; }
                        }
                        """,
                        "price - other.price", "Integer.compare(price, other.price)"),
                method(31, "void launch(Thread worker)", "worker.run();", "worker.start();"),
                method(32,
                        "synchronized void waitForWork() throws InterruptedException",
                        "if (!ready) { wait(); }", "while (!ready) { wait(); }"),
                method(33,
                        "String status(boolean full)",
                        "if (full) { return \"end\"; } else { return \"end\"; }",
                        "if (full) { return \"end\"; } else { return \"open\"; }"),
                method(34, "int flags(int a, int b)", "return a & a;", "return a & b;"));
    }
}
