package ru.akvine.zond.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.codesmell.PackageCycleRule;
import ru.akvine.zond.rules.codesmell.UnusedConfigPropertyRule;
import ru.akvine.zond.rules.codesmell.ValueWithoutDefaultRule;
import ru.akvine.zond.rules.logical.DivisionByZeroRule;
import ru.akvine.zond.rules.logical.JdbcScalarProjectionRule;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;
import ru.akvine.zond.rules.logical.TransactionalRollbackForCheckedExceptionRule;
import ru.akvine.zond.rules.resources.TransactionalHttpCallRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.util.ReflectionTestUtils.setField;

public class EnvironmentStabilityPrecisionTest {
    @TempDir
    public Path folder;

    private static final String APP = """
            package app;
            import remote.Feed;
            @Component public class Jobs {
                Feed feed;
                JdbcTemplate jdbc;
                @Scheduled(fixedRate=1000) public boolean sync() {
                    String result = feed.payload();
                    return result.isBlank();
                }
                @Transactional public void transfer() { feed.send(); }
                public int count() {
                    return jdbc.queryForObject("SELECT count(*), max(id) FROM ledger", Integer.class);
                }
                public int calculate() { return 100 / Fees.total(); }
            }
            """;

    private static final String REMOTE = """
            package remote;
            public class Feed {
                ResponseEntity<String> response;
                RestTemplate rest;
                @Nullable public String payload() { return response.getBody(); }
                public void send() { rest.getForObject("https://example.invalid", String.class); }
            }
            """;

    @Test
    public void changingTestsOrderWorkersAndUnrelatedClasspathKeepsCompleteProductionFindings() throws IOException {
        write("src/main/java/app/Jobs.java", APP);
        write("src/main/java/remote/Feed.java", REMOTE);
        writeFees(2);
        ScanOptions serial = ScanOptions.defaults().withTestRulesOnly(false);
        Scanner first = scanner();
        setField(first, "incremental", false);
        List<Violation> expected = application(first, serial);
        assertThat(expected).extracting(Violation::ruleCode).contains("jr:324", "jr:57", "jr:724");
        assertThat(expected).anyMatch(violation -> violation.ruleCode().equals(new DivisionByZeroRule().code()));
        assertThat(expected).hasSize(4);
        Scanner next = scanner(true);
        setField(next, "cacheDir", folder.resolve("cache").toString());
        ScanOptions parallel = serial.withThreads(4).withClasspath(List.of(unrelatedJar()));
        for (int count : List.of(0, 3, 4, 15)) {
            write("src/test/java/remote/FeedTest.java", """
                    package remote;
                    import app.Jobs;
                    @SpringBootTest @Transactional class FeedTest {
                        @MockBean Feed fake;
                        Jobs jobs;
                        @Test public void setup() throws Exception {
                            when(fake.payload()).thenReturn("OK");
                            verify(fake).send();
                            %s
                        }
                    }
                    class FakeFeed extends Feed {
                        @Override public String payload() { return "TEST"; }
                        @Override public void send() {}
                    }
                    """.formatted("new Feed().payload();\n".repeat(count)));
            assertThat(application(next, parallel)).containsExactlyInAnyOrderElementsOf(expected);
            assertThat(application(next, serial.withSkipTests(true))).containsExactlyInAnyOrderElementsOf(expected);
        }
        writeFees(3);
        List<Violation> changed = application(next, parallel);
        assertThat(changed).containsExactlyInAnyOrderElementsOf(expected.stream()
                .filter(issue -> !issue.ruleCode().equals(new DivisionByZeroRule().code())).toList());
        assertThat(application(first, serial)).containsExactlyInAnyOrderElementsOf(changed);
    }

    @Test
    public void testOverridesAndUnrelatedSignaturesCannotChangeInferredNullability() throws IOException {
        write("src/main/java/app/Feed.java", """
                package app;
                public class Feed {
                    public String readOrNull(boolean empty) {
                        if (empty) {
                            return null;
                        }
                        return "ok";
                    }
                }
                """);
        write("src/main/java/app/Job.java", """
                package app;
                public class Job {
                    Feed service;
                    public int size(boolean empty) {
                        String value = service.readOrNull(empty);
                        return value.length();
                    }
                }
                """);
        ScanOptions options = ScanOptions.defaults().withTestRulesOnly(false);
        Scanner scanner = scanner();
        List<Violation> expected = application(scanner, options);
        assertThat(expected).extracting(Violation::ruleCode).containsExactly("jr:324");
        write("src/test/java/app/Stub.java", """
                package app;
                class Stub extends Feed {
                    @Override public String readOrNull(boolean empty) { return "test"; }
                }
                class Unrelated {
                    public String readOrNull(boolean empty) { return ""; }
                }
                """);
        assertThat(application(scanner, options)).containsExactlyElementsOf(expected);
    }

    @Test
    public void primaryBeanDefinedInTestConfigurationCannotReplaceProductionBean() throws IOException {
        write("src/main/java/app/Send.java", """
                package app;
                interface Sender {
                    void send();
                }
                @Component class Live implements Sender {
                    RestTemplate rest;
                    @Override public void send() { rest.getForObject("https://example.invalid", String.class); }
                }
                class Local implements Sender {
                    @Override public void send() {}
                }
                @Service public class Send {
                    @Autowired Sender sender;
                    @Transactional public void run() { sender.send(); }
                }
                """);
        ScanOptions options = ScanOptions.defaults().withTestRulesOnly(false);
        Scanner scanner = scanner();
        List<Violation> expected = application(scanner, options);
        assertThat(expected).extracting(Violation::ruleCode).containsExactly("jr:57");
        write("src/test/java/app/TestWiring.java", """
                package app;
                @Configuration public class TestWiring {
                    @Bean @Primary public Sender local() { return new Local(); }
                }
                """);
        assertThat(application(scanner, options)).containsExactlyElementsOf(expected);
    }

    @Test
    public void testSpecificProfilesDoNotChangeProductionPropertyEvidence() throws IOException {
        write("src/main/java/app/Service.java", """
                package app;
                public class Service {
                    @Value("${delivery.zone}") String zone;
                }
                """);
        write("src/main/resources/application-local.properties", "delivery.zone=EU\ndelivery.retired=0\n");
        write(".gitignore", "application-local.properties\n");
        Scanner scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), List.of(new ValueWithoutDefaultRule(), new UnusedConfigPropertyRule()),
                (current, total, rule) -> {}, RuleSettings.empty());
        ScanOptions options = ScanOptions.defaults().withTestRulesOnly(false);
        List<Violation> expected = application(scanner, options);
        assertThat(expected).extracting(Violation::ruleCode).containsExactlyInAnyOrder("jr:136", "jr:302");
        write("src/test/resources/application-it.properties", "delivery.zone=US\ndelivery.retired=1\n");
        write("src/test/resources/application.properties", "delivery.zone=DE\ndelivery.retired=2\n");
        assertThat(application(scanner, options)).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(application(scanner, options.withSkipTests(true))).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    public void genuineCyclesRemainVisibleWithinEachSourceSet() throws IOException {
        write("src/main/java/a/A.java", "package a; import b.B; public class A { B b; }");
        write("src/main/java/b/B.java", "package b; import a.A; public class B { A a; }");
        write("src/test/java/a/ATest.java", "package a; import b.BTest; class ATest { BTest b; }");
        write("src/test/java/b/BTest.java", "package b; import a.ATest; class BTest { ATest a; }");
        ScanResult result = scanner().scan(root(), ScanOptions.defaults().withTestRulesOnly(false));
        assertThat(result.violations()).extracting(violation -> violation.file().getFileName().toString())
                .containsExactlyInAnyOrder("A.java", "ATest.java");
    }

    @Test
    public void missingTestReadersDoNotHideInvalidBindingsOrUnusedProductionSettings() throws IOException {
        write("src/main/java/Config.java", """
                @ConfigurationProperties(prefix="delivery") record Config(int retries) {}
                """);
        write("src/main/resources/application-test.properties", "only.in.tests=1\ndelivery.retries=invalid\n");
        write("src/main/resources/application.properties", "unused.production=true\n");
        write("src/test/java/ReaderTest.java", "class ReaderTest { @Value(\"${only.in.tests}\") int value; }");
        ScanOptions all = ScanOptions.defaults().withTestRulesOnly(false);
        List<Violation> full = application(scanner(), all);
        assertThat(full).extracting(Violation::line).containsExactlyInAnyOrder(1, 2);
        assertThat(application(scanner(), all.withSkipTests(true))).containsExactlyInAnyOrderElementsOf(full);
    }

    private Scanner scanner() {
        return scanner(false);
    }

    private Scanner scanner(boolean reversed) {
        List<Rule> rules = List.of(new DivisionByZeroRule(), new PossibleNullDereferenceRule(),
                new JdbcScalarProjectionRule(), new TransactionalHttpCallRule(),
                new TransactionalRollbackForCheckedExceptionRule(), new PackageCycleRule(),
                new UnusedConfigPropertyRule());
        return new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), reversed ? rules.reversed() : rules, (current, total, rule) -> {}, RuleSettings.empty());
    }

    private List<Violation> application(Scanner scanner, ScanOptions options) {
        ScanResult result = scanner.scan(root(), options);
        assertThat(result.failedFiles()).isEmpty();
        return result.violations().stream()
                .filter(violation -> violation.file().startsWith(root().resolve("src/main"))).toList();
    }

    private Path root() {
        return folder.resolve("project");
    }

    private Path unrelatedJar() throws IOException {
        Path path = folder.resolve("unrelated.jar");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
            jar.putNextEntry(new JarEntry("META-INF/example.properties"));
            jar.write(1);
            jar.closeEntry();
        }
        return path;
    }

    private void writeFees(int delta) throws IOException {
        write("src/main/java/app/Fees.java", """
                package app;
                public class Fees {
                    public static int total() { return rate(10) - 36; }
                    public static int rate(int amount) { final int raw = amount + %d; return raw * 3; }
                }
                """.formatted(delta));
    }

    private void write(String name, String content) throws IOException {
        Path file = root().resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
