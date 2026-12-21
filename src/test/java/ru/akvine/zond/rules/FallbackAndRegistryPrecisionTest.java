package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.exceptions.CatchReturnsDefaultRule;
import ru.akvine.zond.rules.resources.UnboundedMapCacheRule;
import ru.akvine.zond.rules.security.JmixUnconstrainedDataManagerRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class FallbackAndRegistryPrecisionTest {
    @Test
    public void creationAloneDoesNotLoadOrSaveAnEntity() {
        String controller = """
                @UiController class Dialog {
                    @Autowired private UnconstrainedDataManager manager;
                    private DataManager dataManager;
                    public void open() {
                        Dto value = this.manager.create(Dto.class);
                        dataManager.unconstrained().create(Item.class);
                        %s
                    }
                }
                """;
        JmixUnconstrainedDataManagerRule rule = new JmixUnconstrainedDataManagerRule();
        assertThat(RuleTests.lines(rule, controller.formatted(""))).isEmpty();
        assertThat(RuleTests.lines(rule, controller.formatted("manager.save(value);"))).containsExactly(2);
        assertThat(RuleTests.lines(rule, controller.formatted("use(manager);"))).containsExactly(2);
        assertThat(RuleTests.lines(rule, controller.formatted("dataManager.unconstrained().remove(value);"))).containsExactly(7);
    }

    @Test
    public void singleLookupByIdentifierMayTranslateMissingRowToOptional() {
        String example = """
                class Repo {
                    private DataManager manager;
                    public Optional<Item> find(Long id) {
                        try {
                            return Optional.of(manager.load(Item.class).condition(PropertyCondition.equal("id", id)).one());
                        } catch (IllegalStateException ex) { return Optional.empty(); }
                    }
                }
                """;
        CatchReturnsDefaultRule rule = new CatchReturnsDefaultRule();
        assertThat(RuleTests.lines(rule, example)).isEmpty();
        assertThat(RuleTests.lines(rule, example.replace("condition(PropertyCondition.equal(\"id\", id))", "id(id)"))).isEmpty();
        assertThat(RuleTests.lines(rule, example.replace("\"id\"", "\"name\""))).containsExactly(6);
        assertThat(RuleTests.lines(rule, example.replace("return Optional.of", "update(); return Optional.of"))).containsExactly(6);
        assertThat(RuleTests.lines(rule, example.replace("DataManager", "RemoteClient"))).containsExactly(6);
    }

    @Test
    public void checkedFallbackRequiresAllConsumersAndAnErrorReport() {
        String example = """
                class Screen {
                    private Data load() {
                        try { return fetch(); }
                        catch (IOException ex) { report(ex); return null; }
                    }
                    private void report(IOException ex) { dialog.message(ex.getMessage()); dialog.show(); }
                    public void refresh() {
                        Data result = load();
                        if (result == null) { clear(); return; }
                        render(result);
                    }
                }
                """;
        CatchReturnsDefaultRule rule = new CatchReturnsDefaultRule();
        assertThat(RuleTests.lines(rule, example)).isEmpty();
        assertThat(RuleTests.lines(rule, example.replace("report(ex);", ""))).containsExactly(4);
        assertThat(RuleTests.lines(rule, example.replace("clear(); return;", "clear();"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, example.replace("render(result);", "render(load());"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, example.replace("clear();", "result.clear();"))).containsExactly(4);
    }

    @Test
    public void tracksSupplierThroughPrivateInitializationAndRejectsEscapingAliases() {
        String example = """
                class Holder {
                    private static final Logger logger = LoggerFactory.getLogger(Holder.class);
                    private Supplier<Data> supplier;
                    private Data current;
                    public Holder() {
                        Supplier<Data> source = () -> read();
                        bind(source);
                    }
                    private void bind(Supplier<Data> supplier) { this.supplier = supplier; }
                    private Data read() {
                        try { return fetch(); }
                        catch (IOException ex) { logger.error("loading", ex); return null; }
                    }
                    public void refresh() {
                        Data value = supplier.get();
                        if (value != null) { current = value; } else { report(); }
                    }
                }
                """;
        CatchReturnsDefaultRule rule = new CatchReturnsDefaultRule();
        assertThat(RuleTests.lines(rule, example)).isEmpty();
        assertThat(RuleTests.lines(rule, example.replace("bind(source);", "bind(source); external(source);"))).containsExactly(12);
        assertThat(RuleTests.lines(rule, example.replace("report();", "use(value);"))).containsExactly(12);
        assertThat(RuleTests.lines(rule, example.replace("report(); }", "report(); } value.use();"))).containsExactly(12);
    }

    @Test
    public void requiresEveryRegistrationToComeFromStartup(@TempDir Path root) {
        assertThat(registry(root.resolve("startup"), "")).isZero();
        assertThat(registry(root.resolve("http"), "@GetMapping public void add(String uri) { addEntry(uri); }")).isOne();
        assertThat(registry(root.resolve("timer"), "@Scheduled public void tick() { collect(); }")).isOne();
        assertThat(registry(root.resolve("reference"), "public void bind() { addListener(Registry::addEntry); }")).isOne();
        assertThat(registry(root.resolve("async"), "@PostConstruct public void bind() { listen(uri -> addEntry(uri)); }")).isOne();
    }

    private int registry(Path directory, String otherCaller) {
        return new ProjectFixture(directory)
                .source("demo/Registry.java", """
                        package demo;
                        public class Registry {
                            private static final Map<String, String> CACHE = new HashMap<>();
                            public static void addEntry(String uri) { CACHE.put(uri, uri); }
                        }
                        """)
                .source("demo/Collector.java", """
                        package demo;
                        import static demo.Registry.*;
                        public class Collector {
                            public static void collect() {
                                List<String> routes = mappings();
                                routes.forEach(route -> addEntry(route));
                            }
                        }
                        """)
                .source("demo/Loader.java", """
                        package demo;
                        import static demo.Collector.collect;
                        import static demo.Registry.addEntry;
                        public class Loader {
                            public void onApplicationEvent(ContextRefreshedEvent event) { collect(); }
                            %s
                        }
                        """.formatted(otherCaller))
                .lines(new UnboundedMapCacheRule()).size();
    }
}
