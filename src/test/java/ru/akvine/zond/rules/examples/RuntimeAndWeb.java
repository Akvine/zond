package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;

public final class RuntimeAndWeb {
    private RuntimeAndWeb() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(228, """
                        @Component @Scope("prototype") class TaskContext {}
                        @Service class Processor { @Autowired private TaskContext context; }
                        """,
                        "TaskContext context;", "ObjectProvider<TaskContext> context;"),
                change(229, """
                        @Component class Wiring {
                            @Bean public Encoder encoder() { return new Encoder(); }
                            @Bean public Port port() { return new Port(encoder()); }
                        }
                        """,
                        "@Component", "@Configuration"),
                change(230, """
                        @Service class Lookup {
                            @Retryable public String read(long id) { return data.read(id); }
                        }
                        """,
                        "@Retryable",
                        """
                        @Recover public String fallback(Exception failure, long id) { return "missing"; }
                            @Retryable
                        """),
                change(231,
                        "@RestController @CrossOrigin(origins = \"*\") class Report { @GetMapping public String title() { return \"title\"; } }",
                        "origins = \"*\"", "origins = \"https://portal.example.org\""),
                change(232, """
                        @RestController class Changes {
                            @PostMapping("/a") @PreAuthorize("isAuthenticated()") public void a() { apply(); }
                            @PostMapping("/b") public void b() { apply(); }
                        }
                        """,
                        "public void b()", "@PreAuthorize(\"isAuthenticated()\") public void b()"),
                change(233, """
                        @Service class Weeks {
                            private EventRepository events;
                            public List<Event> current() { return events.findAll().stream().filter(Event::current).toList(); }
                        }
                        """,
                        "events.findAll().stream().filter(Event::current).toList()", "events.findByCurrentTrue()"),
                change(234, """
                        interface Topics extends JpaRepository<Topic, Long> {
                            @Query("select t from Topic t where t.name like '%news'") List<Topic> byName();
                        }
                        """,
                        "%news", "news%"),
                change(235, """
                        interface Notes extends JpaRepository<Note, Long> {
                            @Modifying @Query("update Note n set n.seen = true where n.id = :id") int mark(Long id);
                        }
                        @Service class Notice {
                            private Notes notes;
                            @Transactional public boolean view(Long id) {
                                Note note = notes.findById(id).orElseThrow();
                                notes.mark(id);
                                return note.isSeen();
                            }
                        }
                        """,
                        "@Modifying", "@Modifying(clearAutomatically = true, flushAutomatically = true)"),
                method(236,
                        "void publish(EntityManager store, List<Tag> tags)",
                        "for (Tag tag : tags) { store.persist(tag); store.flush(); }",
                        "for (Tag tag : tags) { store.persist(tag); } store.flush();"),
                change(237, """
                        @Service class Planner {
                            private TaskRepository tasks;
                            public String label(long id) { Task task = tasks.getReferenceById(id); return task.getName(); }
                        }
                        """,
                        "public String label", "@Transactional(readOnly = true) public String label"),
                change(238, """
                        @Entity class Account { @Id private Long id; }
                        @RestController class Update {
                            @PostMapping public void update(@RequestBody Account account) { apply(account); }
                        }
                        """,
                        "@RequestBody Account account", "@RequestBody AccountDto account"),
                method(239,
                        "void scan(List<String> codes)",
                        "for (String code : codes) { accept(code.matches(\"[A-Z]{2}\")); }",
                        "Pattern pattern = Pattern.compile(\"[A-Z]{2}\"); for (String code : codes) { accept(pattern.matcher(code).matches()); }"),
                change(240, """
                        @Service class Values {
                            public String write(Object item) throws Exception { return new ObjectMapper().writeValueAsString(item); }
                        }
                        """,
                        "public String write(Object item) throws Exception { return new ObjectMapper()",
                        """
                        private final ObjectMapper json = new ObjectMapper();
                            public String write(Object item) throws Exception { return json
                        """),
                method(241,
                        "void report(Map<String, Integer> counts)",
                        "for (String name : counts.keySet()) { print(name, counts.get(name)); }",
                        "counts.forEach(this::print);"),
                method(242,
                        "void ingest(MultipartFile upload) throws IOException",
                        "send(upload.getBytes());",
                        "try (InputStream source = upload.getInputStream()) { send(source); }"),
                method(243,
                        "long total(List<Long> values)",
                        "Long result = 0L; for (Long x : values) { result += x; } return result;",
                        "long result = 0L; for (Long x : values) { result += x; } return result;"),
                method(244,
                        "void execute(Executor executor)",
                        "CompletableFuture.runAsync(this::sync, executor);",
                        "CompletableFuture.runAsync(this::sync, executor).join();"),
                method(245,
                        "void snapshot(List<String> input)",
                        "List<String> copy = Collections.synchronizedList(input); for (String s : copy) { emit(s); }",
                        "List<String> copy = Collections.synchronizedList(input); synchronized (copy) { for (String s : copy) { emit(s); } }"),
                method(246,
                        "void bump(AtomicLong counter)",
                        "counter.set(counter.get() + 1L);", "counter.incrementAndGet();"),
                method(247,
                        "void pull() throws Exception",
                        "while (pending()) { Thread.sleep(50); }", "latch.await(5, TimeUnit.SECONDS);"),
                change(248, """
                        @Service class Updates {
                            private NewsRepository repository;
                            public synchronized void store(News news) { repository.save(news); }
                        }
                        """,
                        "synchronized void store", "void store"),
                method(249,
                        "void send(HttpServletResponse reply)",
                        "Cookie c = new Cookie(\"language\", \"de\"); reply.addCookie(c);",
                        "Cookie c = new Cookie(\"language\", \"de\"); c.setHttpOnly(true); c.setSecure(true); reply.addCookie(c);"),
                method(250,
                        "Object subject(String input)",
                        "return JWT.decode(input).getSubject();", "return verifier.verify(input).getSubject();"),
                method(251,
                        "boolean matches(String token, String expectedToken)",
                        "return token.equals(expectedToken);", "return verifier.matches(token, expectedToken);"),
                method(252,
                        "Path create() throws IOException",
                        "return File.createTempFile(\"log\", \".txt\").toPath();",
                        "return Files.createTempFile(\"log\", \".txt\");"),
                file(253,
                        "src/main/resources/application.properties",
                        "spring.jpa.show-sql=true", "spring.jpa.show-sql=false"),
                file(254,
                        "src/main/resources/application.properties",
                        "spring.datasource.url=jdbc:postgresql://localhost/app",
                        """
                        spring.datasource.url=jdbc:postgresql://localhost/app
                        spring.datasource.hikari.maximum-pool-size=8
                        """),
                file(255,
                        "src/main/resources/application.properties",
                        "spring.profiles.active=prod", "spring.profiles.active=${APP_PROFILE}"),
                change(256, """
                        class Workflow {
                            public void monthly() {
                            requireInvoice();
                            readLines();
                            calculate();
                            price();
                            estimate();
                            reserve();
                            invoice();
                            save();
                            publish();
                            audit();
                            finish();
                            }
                            public void yearly() {
                            requireInvoice();
                            readLines();
                            calculate();
                            price();
                            estimate();
                            reserve();
                            invoice();
                            save();
                            publish();
                            audit();
                            finish();
                            }
                        }
                        """,
                        """
                        public void yearly() {
                            requireInvoice();
                            readLines();
                            calculate();
                            price();
                            estimate();
                            reserve();
                            invoice();
                            save();
                            publish();
                            audit();
                            finish();
                            }
                        """,
                        "public void yearly() { monthly(); }"),
                method(257, "List<Account> accounts()", "return null;", "return List.of();"),
                method(258,
                        "boolean visible(String status)",
                        "return status.equals(\"open\");", "return \"open\".equals(status);"),
                method(259,
                        "int select(boolean vip, boolean trial)",
                        "return vip ? 3 : trial ? 1 : 0;", "if (vip) { return 3; } return trial ? 1 : 0;"),
                method(260, "boolean ready(boolean active)", "return active == true;", "return active;"));
    }
}
