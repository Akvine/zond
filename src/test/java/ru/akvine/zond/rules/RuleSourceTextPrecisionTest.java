package ru.akvine.zond.rules;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.printer.DefaultPrettyPrinter;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.ConsoleOutputRule;
import ru.akvine.zond.rules.concurrency.InheritableThreadLocalWithPoolRule;
import ru.akvine.zond.rules.concurrency.VirtualThreadPitfallRule;
import ru.akvine.zond.rules.logical.AuditingNotEnabledRule;
import ru.akvine.zond.rules.logical.MissingEnableAnnotationRule;
import ru.akvine.zond.rules.performance.HttpClientPerCallRule;
import ru.akvine.zond.rules.performance.RemoteFileIntoMemoryRule;
import ru.akvine.zond.rules.resources.ExecutorQueueSettingsRule;
import ru.akvine.zond.rules.security.DisabledSecurityRule;
import ru.akvine.zond.rules.security.UnboundedPageSizeRule;
import ru.akvine.zond.rules.security.XxeRule;
import ru.akvine.zond.rules.support.SourceMarkers;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class RuleSourceTextPrecisionTest {
    private static final TextFile BUILD = new TextFile(Path.of("build.gradle"), List.of(
            "id 'org.springframework.boot' version '3.3.1'",
            "implementation 'io.github.resilience4j:resilience4j-spring-boot2:1.7.0'"), TextFileType.GRADLE);
    private final CountingPrinter printer = new CountingPrinter();

    public static final class CountingPrinter extends DefaultPrettyPrinter {
        private int chains;
        private final List<String> files = new ArrayList<>();

        @Override
        public String print(Node node) {
            if (node instanceof CompilationUnit unit) {
                files.add(unit.getType(0).getNameAsString());
            }
            if (node instanceof MethodCallExpr) {
                chains++;
            }
            return super.print(node);
        }
    }

    @Test
    public void unrelatedCallsDoNotPrintTheirChains() {
        SourceFile source = parse("Orders", """
                class Orders {
                    void run() { index.all().stream().filter(Objects::nonNull).distinct().toList(); }
                }
                """);
        assertThat(new HttpClientPerCallRule().check(source)).isEmpty();
        assertThat(new RemoteFileIntoMemoryRule().check(source)).isEmpty();
        assertThat(new UnboundedPageSizeRule().checkProject(List.of(source))).isEmpty();
        assertThat(printer.chains).isZero();
    }

    @Test
    public void stillRecognizesFactoriesBuildersResponseTypesAndBothPageOverloads() {
        SourceFile source = parse("Orders", """
                @RestController class Orders {
                    @GetMapping("/orders")
                    void run(@RequestParam int size) {
                        HttpClient.newHttpClient();
                        HttpClients.createSystem();
                        WebClient.builder().build();
                        Other.createSystem();
                        HttpResponse.BodyHandlers.ofByteArray();
                        ResponseTransformer.toBytes();
                        Other.toBytes();
                        PageRequest.of(0, size);
                        Pageable.ofSize(size);
                        Other.ofSize(size);
                    }
                }
                """);
        assertThat(new HttpClientPerCallRule().check(source)).extracting(Violation::line).containsExactly(4, 5, 6);
        assertThat(new RemoteFileIntoMemoryRule().check(source)).extracting(Violation::line).containsExactly(8, 9);
        assertThat(new UnboundedPageSizeRule().checkProject(List.of(source)))
                .extracting(Violation::line).containsExactly(11, 12);
    }

    @Test
    public void poolsOfBothKindsShareTheFileWideRejectionPolicy() {
        String body = """
                class Pools {
                    void start() {
                        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
                        pool.setQueueCapacity(10);
                        new ThreadPoolExecutor(1, 5, 1, SECONDS, new ArrayBlockingQueue<>(2));
                        new ThreadPoolExecutor(1, 5, 1, SECONDS, new ArrayBlockingQueue<>(4));
                    }
                }
                """;
        ExecutorQueueSettingsRule rule = new ExecutorQueueSettingsRule();
        assertThat(rule.checkContext(context(parse("Pools", body))))
                .extracting(Violation::line).containsExactly(4, 5, 6);
        assertThat(rule.checkContext(context(parse("Pools", "/* RejectedExecutionException */ " + body)))).isEmpty();
    }

    @Test
    public void noFullFilePrintingForCandidatesThatDoNotNeedTextEvidence() {
        SourceFile source = parse("App", """
                @Configuration @EnableJpaAuditing
                class App {
                    // AuditorAware, RetryAspect, ofVirtual()
                    @CreatedDate Instant created;
                    static void main(String[] args) { System.out.println("ok"); }
                    synchronized int size() { return 1; }
                    void run() {
                        OtherFactory.newInstance();
                        http.anyRequest().permitAll();
                        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
                        pool.setMaxPoolSize(50);
                    }
                }
                """);
        ScanContext context = context(source);
        assertThat(new DisabledSecurityRule().check(source)).hasSize(1);
        assertThat(new XxeRule().check(source)).isEmpty();
        assertThat(new ConsoleOutputRule().check(source)).isEmpty();
        assertThat(new ExecutorQueueSettingsRule().checkContext(context)).hasSize(1);
        assertThat(new AuditingNotEnabledRule().checkProject(context.sources())).isEmpty();
        assertThat(new MissingEnableAnnotationRule().checkContext(context)).isEmpty();
        assertThat(new VirtualThreadPitfallRule().checkContext(context)).isEmpty();
        assertThat(new InheritableThreadLocalWithPoolRule().checkProject(context.sources())).isEmpty();
        assertThat(printer.files).isEmpty();
    }

    @Test
    public void printsOnlyTheFileWithTheRelevantProjectMarker() {
        SourceFile worker = parse("Worker", "class Worker { synchronized void run() { Thread.sleep(1); } }");
        SourceFile other = parse("Other", "class Other { String status = \"online\"; }");
        SourceFile virtual = parse("Virtual", "class Virtual { Object factory = Thread.ofVirtual ( ).factory(); }");
        VirtualThreadPitfallRule rule = new VirtualThreadPitfallRule();
        assertThat(rule.checkContext(context(worker, other))).isEmpty();
        assertThat(printer.files).isEmpty();
        ConfigFile config = new ConfigFile(Path.of("application.properties"),
                List.of(new ConfigProperty("spring.threads.virtual.enabled", "true", 1)));
        assertThat(rule.checkContext(new ScanContext(Path.of("."), List.of(worker, virtual), List.of(config), List.of())))
                .hasSize(1);
        assertThat(printer.files).isEmpty();
        assertThat(rule.checkContext(context(worker, other, virtual))).extracting(Violation::file)
                .containsExactly(worker.path());
        assertThat(printer.files).containsExactly("Virtual");
    }

    @Test
    public void keepsCommentsLiteralsAndTheFirstMatchingPoolAcrossFiles() {
        SourceFile entity = parse("Entry", """
                @Configuration @EnableJpaAuditing
                class Entry {
                    @CreatedBy String author;
                    InheritableThreadLocal<String> user = new InheritableThreadLocal<>();
                }
                """);
        SourceFile other = parse("Other", "class Other { String config = \"customAuditorAwareBean\"; }");
        SourceFile pool = parse("Pool", "/* Executors.newFixedThreadPool */ class Pool {}");
        SourceFile last = parse("Last", "class Last { String comment = \"CompletableFuture.runAsync\"; }");
        List<SourceFile> files = List.of(entity, other, pool, last);
        assertThat(new AuditingNotEnabledRule().checkProject(List.of(entity))).hasSize(1);
        assertThat(new AuditingNotEnabledRule().checkProject(files)).isEmpty();
        assertThat(new InheritableThreadLocalWithPoolRule().checkProject(files)).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("Executors.newFixedThreadPool"));
        assertThat(printer.files).containsExactly("Other", "Pool");
    }

    @Test
    public void checksOwnAspectsOnlyAfterFindingAResilientMethodWithAMismatchedStarter() {
        SourceFile client = parse("Client", """
                import io.github.resilience4j.ratelimiter.annotation.RateLimiter;
                class Client {
                    @RateLimiter(name = "api") void load() {}
                    @Retry(name = "api") void save() {}
                }
                """);
        SourceFile aspect = parse("Aspect", "class Aspect { /* custom RetryAspect */ }");
        MissingEnableAnnotationRule rule = new MissingEnableAnnotationRule();
        assertThat(rule.checkContext(context(aspect))).isEmpty();
        assertThat(printer.files).isEmpty();
        assertThat(rule.checkContext(context(client))).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("load", "методов в проекте: 2"));
        assertThat(rule.checkContext(context(client, aspect))).isEmpty();
        assertThat(printer.files).contains("Aspect");
    }

    @Test
    public void retainsFileWideSecurityAndRejectionMarkersAndMixedParserOrder() {
        String program = """
                class Config {
                    void run() {
                        http.csrf().disable();
                        http.anyRequest().permitAll();
                        new SAXReader();
                        DocumentBuilderFactory.newInstance();
                        new ThreadPoolExecutor(1, 5, 1, SECONDS, new ArrayBlockingQueue<>(2));
                    }
                }
                """;
        SourceFile plain = parse("Config", program);
        SourceFile marked = parse("Marked", "/* jwt FEATURE_SECURE_PROCESSING RejectedExecutionException */\n" + program);
        assertThat(new DisabledSecurityRule().check(plain)).extracting(Violation::line).containsExactly(3, 4);
        assertThat(new DisabledSecurityRule().check(marked)).extracting(Violation::line).containsExactly(5);
        assertThat(new XxeRule().check(plain)).extracting(Violation::line).containsExactly(5, 6);
        assertThat(new XxeRule().check(marked)).isEmpty();
        assertThat(new ExecutorQueueSettingsRule().checkContext(context(plain))).hasSize(1);
        assertThat(new ExecutorQueueSettingsRule().checkContext(context(marked))).isEmpty();
    }

    @Test
    public void sourceMarkerFilterAgreesWithPrintedTextEvenAfterTokenRemoval() {
        SourceMarkers markers = new SourceMarkers("ofVirtual()", "AuditorAware", "resilience4j.springboot3");
        for (String code : List.of(
                "import io.github.resilience4j.springboot3.Config; class Example {}",
                "class Example { Runnable r = Service::createAuditorAware; }",
                "class Example { String s = \"\"\"\n  ofVirtual()\n  \"\"\"; }",
                "class Example { /** AuditorAware */ void run() {} }",
                "class Example { /* AuditorAware */ }",
                "class Example { void ofVirtual(int parameter) {} }",
                "class Example { void run() { Thread.ofVirtual ( ); } }",
                "class Example { String s = \"plain\"; }")) {
            SourceFile source = parse("Example", code);
            boolean matched = markers.matches(source);
            String text = source.text();
            assertThat(matched).as(code).isEqualTo(text.contains("ofVirtual()") || text.contains("AuditorAware")
                    || text.contains("resilience4j.springboot3"));
        }
    }

    public SourceFile parse(String type, String code) {
        SourceFile file = RuleTests.parse(Path.of(type + ".java"), code);
        FileSystemSourceLoader.dropTokens(file.unit());
        file.unit().removeData(Node.LINE_SEPARATOR_KEY);
        file.unit().printer(printer);
        return file;
    }

    public ScanContext context(SourceFile... files) {
        return new ScanContext(Path.of("."), List.of(files), List.of(), List.of(BUILD));
    }
}
