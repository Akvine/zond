package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.members;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;

public final class PersistenceAndBoundaries {
    private PersistenceAndBoundaries() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(73,
                        "boolean overdue(Stream<Task> tasks)",
                        "return tasks.filter(Task::late).findFirst().isPresent();", "return tasks.anyMatch(Task::late);"),
                method(74,
                        "Optional<Integer> cheapest(List<Integer> prices)",
                        "return prices.stream().sorted().findFirst();",
                        "return prices.stream().min(Comparator.naturalOrder());"),
                method(75,
                        "void apply(List<Item> items, List<Price> fees)",
                        """
                        for (Item item : items) {
                            long total = fees.stream().mapToLong(Price::cents).sum();
                            item.apply(total);
                        }
                        """,
                        """
                        long total = fees.stream().mapToLong(Price::cents).sum();
                        for (Item item : items) { item.apply(total); }
                        """),
                change(76, """
                        class Context {
                            private static final ThreadLocal<String> NAME = new ThreadLocal<>();
                            public void invoke(String name) { NAME.set(name); run(); }
                        }
                        """,
                        "NAME.set(name); run();", "NAME.set(name); try { run(); } finally { NAME.remove(); }"),
                members(77,
                        "private final ExecutorService queue = Executors.newCachedThreadPool();",
                        """
                        private final ExecutorService queue = new ThreadPoolExecutor(
                                2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(20));
                        """),
                method(78,
                        "void batch(Runnable job)",
                        "ExecutorService team = Executors.newFixedThreadPool(2); team.execute(job);",
                        "ExecutorService team = Executors.newFixedThreadPool(2); try { team.execute(job); } finally { team.shutdown(); }"),
                method(79,
                        "void launch(ExecutorService pool, List<Runnable> jobs) throws Exception",
                        "for (Runnable job : jobs) { Future<?> done = pool.submit(job); done.get(); }",
                        """
                        List<Future<?>> tasks = new ArrayList<>();
                        for (Runnable job : jobs) { tasks.add(pool.submit(job)); }
                        for (Future<?> task : tasks) { task.get(); }
                        """),
                change(80, "@Entity @Data class Badge { @Id private Long id; }", "@Data", "@Getter"),
                change(81, """
                        @Entity @EqualsAndHashCode class Badge {
                            @Id private Long id;
                            @OneToMany private List<Award> awards;
                        }
                        """,
                        "@OneToMany", "@EqualsAndHashCode.Exclude @OneToMany"),
                change(82, """
                        @Entity @ToString class Badge {
                            @Id private Long id;
                            @ManyToOne private User user;
                        }
                        """,
                        "@ManyToOne", "@ToString.Exclude @ManyToOne"),
                change(83, """
                        @Entity @Getter class Folder { @Id private Long id; @OneToMany private List<Page> pages; }
                        @Service class Index {
                            private FolderRepository folders;
                            public int count(Long id) {
                                Folder current = folders.findById(id).orElseThrow();
                                return current.getPages().size();
                            }
                        }
                        """,
                        "public int count", "@Transactional(readOnly = true) public int count"),
                change(84, """
                        enum State { NEW, PAID }
                        @Entity class Invoice { @Id private Long id; @Enumerated(EnumType.ORDINAL) private State state; }
                        """,
                        "ORDINAL", "STRING"),
                change(85,
                        "@Entity class Stock { @Id private Long id; private int count; }",
                        "private int count;", "private int count; @Version private int revision;"),
                change(86, """
                        class Items {
                            private ItemRepository repository;
                            public Object read() { return repository.findAll(); }
                        }
                        """,
                        "findAll()", "findAll(PageRequest.of(0, 100))"),
                change(87, """
                        @RestController class Search {
                            @GetMapping("/by-label") public void read(@RequestParam String label) throws SQLException {
                                try (Statement query = connection.createStatement()) {
                                    query.executeQuery("select title from labels where tag = '" + label + "'");
                                }
                            }
                        }
                        """,
                        """
                        try (Statement query = connection.createStatement()) {
                                    query.executeQuery("select title from labels where tag = '" + label + "'");
                                }
                        """,
                        """
                        try (PreparedStatement query = connection.prepareStatement("select title from labels where tag = ?")) {
                                    query.setString(1, label);
                                    query.executeQuery();
                                }
                        """),
                change(88, """
                        @Component class Events {
                            private final ExecutorService workers = Executors.newFixedThreadPool(2);
                            public void submit() { MDC.put("job", token()); workers.execute(this::run); }
                        }
                        """,
                        "Executors.newFixedThreadPool(2)", "new MdcExecutor(pool)"),
                method(89,
                        "void remove(JdbcTemplate db)",
                        "db.update(\"delete from audit_rows\");",
                        "db.update(\"delete from audit_rows where expired = ?\", true);"),
                method(90,
                        "void update(JdbcTemplate db)",
                        "db.update(\"update entries set ready = false\");",
                        "db.update(\"update entries set ready = false where id = ?\", entry);"),
                method(91,
                        "void save(JdbcTemplate jdbc, List<Object[]> rows)",
                        "for (Object[] row : rows) { jdbc.update(\"insert into tags(name) values (?)\", row); }",
                        "jdbc.batchUpdate(\"insert into tags(name) values (?)\", rows);"),
                method(92,
                        "void write(Path file) throws IOException",
                        "OutputStream out = Files.newOutputStream(file); out.write(bytes); out.close();",
                        "try (OutputStream out = Files.newOutputStream(file)) { out.write(bytes); }"),
                method(93,
                        "void audit(Logger logger, String name)",
                        "logger.info(\"key = \" + name);", "logger.info(\"key = {}\", name);"),
                method(94,
                        "void report(Logger log, List<String> rows)",
                        "for (String row : rows) { log.info(\"row={}\", row); }", "log.info(\"rows={}\", rows.size());"),
                method(95,
                        "void trace(HttpServletRequest request, Logger log)",
                        "log.debug(\"header={}\", request.getHeader(\"Authorization\"));",
                        "log.debug(\"header={}\", request.getHeader(\"Accept\"));"),
                change(96, """
                        @Entity @Getter class Team { @Id private Long id; @OneToMany private List<User> members; }
                        class Summary {
                            public void visit(List<Team> teams, User user) {
                                for (Team team : teams) { recordValue(team.getMembers().size()); }
                            }
                        }
                        """,
                        "@OneToMany", "@Transient"),
                change(97, """
                        @Entity @Getter class Team { @Id private Long id; @OneToMany private List<User> members; }
                        class Summary {
                            public void visit(List<Team> teams, User user) {
                                for (Team team : teams) { recordValue(team.getMembers().contains(user)); }
                            }
                        }
                        """,
                        "@OneToMany", "@Transient"),
                change(98,
                        "@Entity class Club { @Id private Long id; @ManyToMany private List<Guest> guests; }",
                        "@ManyToMany", "@OneToMany"),
                change(99,
                        "@Entity class Ticket { @Id private Long id; @ManyToOne(fetch = FetchType.EAGER) private Trip trip; }",
                        "EAGER", "LAZY"),
                change(100, "@Entity final class Counter { @Id private Long id; }", "final class", "class"),
                change(101,
                        "@Entity class Score { @Id private Long id; public Score(Long id) { this.id = id; } }",
                        "public Score(Long", "protected Score() {} public Score(Long"),
                change(102, "@Entity class Unit { private String code; }", "private String", "@Id private String"),
                change(103, """
                        @Service class Publishing {
                            @Transactional public void publish() { CompletableFuture.runAsync(this::notifySubscribers); }
                        }
                        """,
                        "CompletableFuture.runAsync(this::notifySubscribers);", "notifySubscribers();"),
                members(104,
                        "public void plot(int x, int y, int w, int h, Color fill, boolean clip) { render(); }",
                        "public void plot(Rect bounds, Color fill, boolean clip) { render(); }"),
                method(105,
                        "void read()",
                        "try { load(); } catch (IOException cause) { throw new IllegalStateException(\"read\"); }",
                        "try { load(); } catch (IOException cause) { throw new IllegalStateException(\"read\", cause); }"),
                method(106,
                        "MessageDigest digest() throws Exception",
                        "return MessageDigest.getInstance(\"MD5\");", "return MessageDigest.getInstance(\"SHA-256\");"),
                method(107,
                        "SecurityFilterChain filters(HttpSecurity http) throws Exception",
                        "http.csrf().disable(); return http.build();", "return http.build();"),
                method(108,
                        "void label(HttpServletResponse response, String name)",
                        "response.setHeader(\"Content-Disposition\", \"attachment; filename=\" + name);",
                        "response.setHeader(\"Content-Disposition\", \"attachment\");"),
                method(109,
                        "SecureRandom random()",
                        "SecureRandom rng = new SecureRandom(); rng.setSeed(42L); return rng;",
                        "return new SecureRandom();"),
                method(110, "Workbook export()", "return new XSSFWorkbook();", "return new SXSSFWorkbook(50);"),
                change(111, """
                        class Batch { private List<Long> ids; }
                        @RestController class Report {
                            @PostMapping("/report") public void accept(@Valid @RequestBody Batch request) { submit(request); }
                        }
                        """,
                        "private List<Long>", "@Size(max = 15) private List<Long>"),
                method(112,
                        "void build()",
                        """
                        append(section1);
                        append(section2);
                        append(section3);
                        append(section4);
                        append(section5);
                        append(section6);
                        append(section7);
                        append(section8);
                        append(section9);
                        append(section10);
                        append(section11);
                        append(section12);
                        append(section13);
                        append(section14);
                        append(section15);
                        append(section16);
                        append(section17);
                        append(section18);
                        append(section19);
                        append(section20);
                        append(section21);
                        append(section22);
                        append(section23);
                        append(section24);
                        append(section25);
                        append(section26);
                        append(section27);
                        append(section28);
                        append(section29);
                        append(section30);
                        append(section31);
                        append(section32);
                        append(section33);
                        append(section34);
                        append(section35);
                        append(section36);
                        append(section37);
                        append(section38);
                        append(section39);
                        append(section40);
                        append(section41);
                        append(section42);
                        append(section43);
                        append(section44);
                        append(section45);
                        append(section46);
                        append(section47);
                        append(section48);
                        append(section49);
                        append(section50);
                        append(section51);
                        append(section52);
                        append(section53);
                        append(section54);
                        """,
                        "for (Section section : sections) { append(section); }"),
                method(113,
                        "void run(boolean a, boolean b, boolean c, boolean d, boolean e)",
                        "if (a) { if (b) { if (c) { if (d) { if (e) { store(); } } } } }",
                        "if (a && b && c && d && e) { store(); }"),
                method(114,
                        "int page(String input)",
                        "return Integer.parseInt(input);",
                        "try { return Integer.parseInt(input); } catch (NumberFormatException problem) { throw new BadPage(problem); }"),
                method(115, "void create(boolean allowed)", "if (allowed); { insert(); }", "if (allowed) { insert(); }"),
                method(116,
                        "boolean valid(boolean value, boolean flag)",
                        "if (value = flag) { return true; } return false;",
                        "if (value == flag) { return true; } return false;"));
    }
}
