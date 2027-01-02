package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.rules.logical.ProfileSpecificBeanMissingRule;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.SpringEnvironments;
import ru.akvine.zond.services.RulePlan;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class BeanAcquisitionPrecisionTest {
    private static final String JOB = """
            import org.springframework.beans.factory.ObjectProvider;
            import org.springframework.context.ApplicationContext;
            import java.util.*;
            @Component @Lazy %s class Catalog {
                ProductRepository dao;
                RestTemplate remote;
                @PostConstruct public void initialize() {
                    dao.findAll();
                    remote.getForObject("/items", String.class);
                }
            }
            @Service class Job {
                ApplicationContext context;
                ObjectProvider<Catalog> catalog;
                public Catalog load() { return context.getBean(Catalog.class); }
                public void compute(List<Integer> ids) {
                    for (int id : ids) { %s; }
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"context.getBean(Catalog.class)", "catalog.getObject()", "load()"})
    public void repeatedCreationDependsOnScope(String call) {
        for (Rule rule : List.of(new RepositoryCallInLoopRule(), new HttpCallInLoopRule())) {
            assertThat(RuleTests.lines(rule, JOB.formatted("@Scope(\"prototype\")", call)))
                    .as(rule.code()).containsExactly(17);
            for (String scope : List.of("", "@Scope(\"singleton\")", "@RequestScope")) {
                assertThat(RuleTests.lines(rule, JOB.formatted(scope, call))).as(scope).isEmpty();
            }
        }
    }

    @Test
    public void registrationMethodCanSelectTheScopeAndInitializationCallback() {
        String source = JOB.formatted("", "context.getBean(\"offer\", Catalog.class)")
                .replace("@Component @Lazy ", "").replace("@PostConstruct ", "") + """
                @Configuration class Config {
                    @Bean(name="offer", initMethod="initialize") @Scope("prototype")
                    public Catalog offers() { return new Catalog(); }
                }
                """;
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), source)).containsExactly(17);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), source.replace("\"offer\", Catalog", "\"other\", Catalog")))
                .isEmpty();
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), source.replace("prototype", "singleton"))).isEmpty();
    }

    @Test
    public void excludesLookalikeFactory() {
        String sample = JOB.formatted("@Scope(\"prototype\")", "context.getBean(Catalog.class)")
                .replace("org.springframework.context.ApplicationContext", "example.ApplicationContext");
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), sample)).isEmpty();
    }

    public ScanContext context() {
        String source = """
                interface Registry { void ping(); }
                @Component @Profile("db") class Remote implements Registry {
                    RestTemplate http;
                    public void ping() { http.getForObject("/ping", String.class); }
                }
                @Component @Profile("local") class Local implements Registry {
                    public void ping() {}
                }
                @Service class Job {
                    @Autowired Registry registry;
                    public void check(List<String> codes) {
                        for (String code : codes) { registry.ping(); }
                    }
                }
                """;
        List<ConfigFile> config = List.of(new ConfigFile(Path.of("application.properties"), List.of(
                new ConfigProperty("spring.profiles.active", "local", 1),
                new ConfigProperty("spring.profiles.group.production", "db,eu", 2))),
                new ConfigFile(Path.of("application-db.properties"), List.of(new ConfigProperty("mode", "db", 1))),
                new ConfigFile(Path.of("application-eu.properties"), List.of(new ConfigProperty("mode", "eu", 1))));
        return new ScanContext(Path.of("."), RuleTests.project(Map.of("Job.java", source)), config, List.of());
    }

    @Test
    public void eachEnvironmentHasItsOwnBeanGraphAndPropertyPrecedence() {
        ScanContext context = context();
        RuleSettings settings = new RuleSettings(new MockEnvironment()
                .withProperty("zond.analysis.spring-profiles", "production")
                .withProperty("zond.analysis.spring-profile-sets", "offline;local;local"));
        RulePlan plan = RulePlan.select(List.of(new HttpCallInLoopRule()), settings, ScanOptions.defaults());
        ScanContext part = plan.prepareParts(context).getFirst();
        assertThat(settings.analysisKey()).isNotEqualTo(RuleSettings.empty().analysisKey());
        assertThat(SpringEnvironments.models(part)).extracting(SpringEnvironments.Model::label)
                .containsExactly("production", "offline", "local");
        assertThat(SpringConditions.of(part).setting("mode")).contains("eu");
        assertThat(new HttpCallInLoopRule().checkProject(part.sources())).hasSize(1);
        assertThat(new ProfileSpecificBeanMissingRule().checkContext(part)).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("offline").doesNotContain("production"));
        ScanContext other = context();
        SpringConditions.install(List.of(other));
        assertThat(new HttpCallInLoopRule().checkProject(other.sources())).isEmpty();
    }

    @Test
    public void malformedProfilesAreNotSilentlyEnabled() {
        assertThatThrownBy(() -> SpringEnvironments.parse("a,,b", "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpringEnvironments.parse("", "dev;;prod")).isInstanceOf(IllegalArgumentException.class);
    }
}
