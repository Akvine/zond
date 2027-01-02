package ru.akvine.zond.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;
import ru.akvine.zond.rules.logical.ProfileSpecificBeanMissingRule;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.RepeatedQueryInMethodRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ProfileScansTest {
    @TempDir
    public Path folder;

    public void sources() throws IOException {
        Files.writeString(folder.resolve("application.properties"), """
                spring.profiles.active=local
                spring.profiles.group.production=server,eu
                spring.cache.type=simple
                """);
        Files.writeString(folder.resolve("application-eu.properties"), "spring.cache.type=none\n");
        Files.writeString(folder.resolve("application-server.properties"), "mode=server\n");
        Files.writeString(folder.resolve("Job.java"), """
                import java.util.List;
                import org.springframework.cache.annotation.Cacheable;
                interface CatalogRepository extends JpaRepository<Item, Long> {
                    @Cacheable("items") Item findByCode(String code);
                }
                interface Registry { void ping(); }
                @Component @Profile("server") class Remote implements Registry {
                    RestTemplate http;
                    public void ping() { http.getForObject("/ping", String.class); }
                }
                @Component @Profile("local") class Local implements Registry {
                    public void ping() {}
                }
                @Service class Job {
                    @Autowired Registry registry;
                    CatalogRepository catalog;
                    public void check(List<String> codes) {
                        for (String code : codes) { registry.ping(); }
                    }
                    public void load(String code) {
                        catalog.findByCode(code);
                        catalog.findByCode(code);
                    }
                    public void errors() {
                        try { load("item"); }
                        catch (RuntimeException error) { throw new IllegalArgumentException(); }
                    }
                }
                """);
    }

    public ScanResult scan(String main, String scenarios, List<Integer> positions) {
        RuleSettings settings = new RuleSettings(new MockEnvironment()
                .withProperty("zond.analysis.spring-profiles", main)
                .withProperty("zond.analysis.spring-profile-sets", scenarios));
        List<Rule> rules = List.of(new HttpCallInLoopRule(), new ProfileSpecificBeanMissingRule(),
                new RepeatedQueryInMethodRule(), new LostExceptionCauseRule());
        Scanner scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), rules, (number, count, rule) -> positions.add(number), settings);
        return scanner.scanWithCache(folder, ScanOptions.defaults().withThreads(1), folder.resolve("memo"));
    }

    public List<String> messages(ScanResult report, Rule rule) {
        return report.violations().stream().filter(issue -> issue.ruleCode().equals(rule.code()))
                .map(Violation::message).toList();
    }

    @Test
    public void runsAllRulesAgainstIsolatedGraphsAndMergesCommonResults() throws IOException {
        sources();
        List<Integer> positions = new ArrayList<>();
        ScanResult result = scan("local", "production;offline;offline", positions);
        assertThat(messages(result, new HttpCallInLoopRule())).singleElement().asString()
                .contains("production").doesNotContain("offline");
        assertThat(messages(result, new RepeatedQueryInMethodRule())).singleElement().asString()
                .contains("production");
        assertThat(messages(result, new ProfileSpecificBeanMissingRule())).singleElement().asString()
                .contains("offline").doesNotContain("production");
        assertThat(messages(result, new LostExceptionCauseRule())).singleElement().asString()
                .doesNotContain("Профили Spring");
        assertThat(result.rulesCount()).isEqualTo(4);
        assertThat(result.timings()).hasSize(4).extracting(RuleTiming::code).doesNotHaveDuplicates();
        assertThat(positions).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
        assertThat(scan("local", "production;offline", new ArrayList<>()).violations())
                .containsExactlyElementsOf(result.violations());
        assertThat(messages(scan("local", "", new ArrayList<>()), new HttpCallInLoopRule())).isEmpty();
    }

    @Test
    public void keepsAutomaticSelectionAndDoesNotContaminateTheNextRun() throws IOException {
        sources();
        ScanResult result = scan("", "production", new ArrayList<>());
        assertThat(messages(result, new HttpCallInLoopRule())).singleElement().asString().contains("production");
        assertThat(messages(scan("", "", new ArrayList<>()), new HttpCallInLoopRule())).isEmpty();
        assertThat(messages(scan("production", "", new ArrayList<>()), new HttpCallInLoopRule())).hasSize(1);
    }
}
