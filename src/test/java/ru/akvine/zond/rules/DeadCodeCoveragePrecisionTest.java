package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;
import ru.akvine.zond.rules.support.ExecutionSources;

public class DeadCodeCoveragePrecisionTest {
    private static final String APP = "@SpringBootApplication public class App { private Operations tasks; }";
    private static final String BEAN = "@Service public class Reports { @Async public void export() {} }";

    @Test
    public void scopesAbsenceOfCallsAndReferencesToTheScannedSources() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "app/src/main/java/App.java", APP,
                "app/src/main/java/Operations.java", "public class Operations { public void rare() {} }",
                "app/src/main/java/Reports.java", BEAN,
                "app/src/main/java/Helper.java", "public class Helper {}"));
        ExecutionSources.register(Path.of("app"), files, ScanOptions.defaults().withSkipTests(true));

        List<Violation> classes = new UnusedClassRule().checkProject(files);
        List<Violation> methods = new UnusedMethodRule().checkProject(files);
        assertThat(classes).hasSize(2).allSatisfy(issue ->
                assertThat(issue.message()).contains("тесты исключены").doesNotContain("нигде в проекте"));
        assertThat(methods).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("Operations.rare", "тесты исключены").doesNotContain("нигде в проекте"));
    }

    @Test
    public void recognizesPassiveAsyncServicesThatAreOnlyInjectedIntoTests() {
        Map<String, String> files = Map.of(
                "app/src/main/java/App.java", APP,
                "app/src/main/java/Reports.java", BEAN,
                "app/src/test/java/ReportsTest.java", """
                        class ReportsTest {
                            @Autowired Reports reports;
                            @Test public void exportReport() { reports.export(); }
                        }
                        """);
        assertThat(RuleTests.checkProject(new UnusedClassRule(), files))
                .singleElement().satisfies(issue -> assertThat(issue.message())
                        .contains("Reports", "только в тестах", "ReportsTest").doesNotContain("нет ссылок"));
    }

    @Test
    public void keepsLifecycleCallbacksAndSideEffectsOfFieldInitialization() {
        Map<String, String> files = Map.of(
                "app/src/main/java/App.java", APP,
                "app/src/main/java/Jobs.java", """
                        @Service class Jobs { @Scheduled(fixedRate=1000) public void run() {} }
                        @Service class Feed {
                            private final Handle handle = Registry.register(this);
                            public void publish() {}
                        }
                        @Service class Events { @EventListener public void begin(Started event) {} }
                        @Component class Worker { @PostConstruct public void start() {} }
                        """,
                "app/src/test/java/JobsTest.java", "class JobsTest { Jobs jobs; Feed feed; Worker worker; Events events; }");
        assertThat(RuleTests.checkProject(new UnusedClassRule(), files)).isEmpty();
        assertThat(RuleTests.checkProject(new UnusedClassRule(), Map.of("App.java", APP,
                "Jobs.java", files.get("app/src/main/java/Jobs.java")))).isEmpty();
    }
}
