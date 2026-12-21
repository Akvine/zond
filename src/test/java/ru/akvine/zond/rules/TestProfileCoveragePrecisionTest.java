package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.ValueWithoutDefaultRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class TestProfileCoveragePrecisionTest {
    private static final String CONFIG = """
            @TestConfiguration class Setup {
                @Bean public Reader reader() { return new Reader(); }
            }
            class Reader {
                @Value("${reader.folder}") private String folder;
            }
            """;
    private static final String TEST = """
            @SpringBootTest @ActiveProfiles("test") @Import({Setup.class})
            class ImportTest {}
            """;

    @Test
    public void matchProfileOfTestImportingFixtureFactory() {
        assertThat(scan(CONFIG, TEST)).isEmpty();
        assertThat(scan(CONFIG, TEST.replace("\"test\"", "profiles = {\"test\", \"integration\"}"))).isEmpty();
        assertThat(scan(CONFIG, TEST.replace("Setup.class", "Another.class"))).hasSize(1);
        assertThat(scan(CONFIG, TEST.replace("\"test\"", "\"stage\""))).hasSize(1);
        assertThat(scan(CONFIG, TEST + "@SpringBootTest @Import(Setup.class) class OtherTest {}")).hasSize(1);
        assertThat(scan(CONFIG.replace("class Reader", "@Component class Reader"), TEST)).hasSize(1);
        assertThat(scan(CONFIG.replace("@TestConfiguration", "@Configuration"), TEST)).hasSize(1);
    }

    @Test
    public void directTestInjectionRequiresAStaticActiveProfile() {
        String test = """
                @SpringBootTest @ActiveProfiles("test") class ReaderTest {
                    @Value("${reader.folder}") private String folder;
                }
                """;
        assertThat(scan("class Setup {}", test)).isEmpty();
        assertThat(scan("class Setup {}", test.replace("\"test\"", "resolver = Resolver.class"))).hasSize(1);
        assertThat(scan("class Setup {}", test.replace("@ActiveProfiles", "@other.ActiveProfiles"))).hasSize(1);
    }

    private List<Violation> scan(String config, String tests) {
        ConfigFile settings = new ConfigFile(Path.of("src/test/resources/application-test.properties"),
                List.of(new ConfigProperty("reader.folder", "fixtures", 1)));
        ScanContext context = new ScanContext(Path.of("."), RuleTests.project(Map.of(
                "src/test/java/Setup.java", config, "src/test/java/ImportTest.java", tests)), List.of(settings), List.of());
        return new ValueWithoutDefaultRule().checkContext(context);
    }
}
