package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedConfigPropertyRule;
import ru.akvine.zond.rules.logical.MissingMicroProfileConfigRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class MicroProfileConfigPrecisionTest {
    @TempDir
    public Path folder;

    @Test
    public void resolvesImplicitNamesAndSkipsOptionalAndDefaultedValues() {
        String source = """
                package demo;
                import org.eclipse.microprofile.config.inject.ConfigProperty;
                class Reader {
                    @ConfigProperty String region;
                    @ConfigProperty(name="batch.size", defaultValue="3") int size;
                    @ConfigProperty(name="queue.enabled") Optional<Boolean> enabled;
                    @ConfigProperty(name="queue.capacity") OptionalInt capacity;
                    @ConfigProperty(name="forecast.unit", defaultValue="") String unit;
                    @ConfigProperty(name="metrics.interval") Supplier<Duration> interval;
                    public Reader(@ConfigProperty(name="queue.limit") int limit) {}
                }
                """;
        String properties = "demo.Reader.region=us\nqueue.limit=3\n";
        ScanContext context = sample(source + "@@application.properties\n" + properties);
        assertThat(check(context)).singleElement().satisfies(v -> assertThat(v.message()).contains("forecast.unit"));
        assertThat(new UnusedConfigPropertyRule().checkContext(context)).isEmpty();
        assertThat(check(sample(source + "@@application.properties\nforecast.unit=cm"))).hasSize(2);
    }

    @Test
    public void honorsProfilesEnvironmentAndStandardConfigDirectory() {
        String code = """
                import org.eclipse.microprofile.config.inject.ConfigProperty;
                class Rates {
                    @ConfigProperty(name="rates.url") String url;
                    @ConfigProperty(name="rates.timeout") int timeout;
                    @ConfigProperty(name="rates.max-age") int age;
                    @ConfigProperty(name="rates.retry") int retry;
                }
                """;
        ProjectFixture app = new ProjectFixture(folder).source("Rates.java", code)
                .write("src/main/resources/META-INF/microprofile-config.properties", "rates.url=https://example.test\n")
                .write("src/main/resources/META-INF/microprofile-config-dev.properties", "rates.timeout=10\n")
                .write("src/main/resources/microprofile-config.properties", "rates.retry=2\n")
                .write("Dockerfile", "FROM scratch\nENV RATES_MAX_AGE=60\n");
        assertThat(app.context().configFiles()).hasSize(2);
        assertThat(app.check(new MissingMicroProfileConfigRule())).singleElement()
                .satisfies(v -> assertThat(v.message()).contains("rates.retry"));
    }

    @Test
    public void mapsInheritedNestedAndOptionalGroupsWithoutRequiringDefaults() {
        String code = """
                import io.smallrye.config.*;
                @ConfigMapping(prefix="jobs")
                public interface Jobs extends Common {
                    @WithName("active") boolean enabled();
                    @WithDefault("200") int limit();
                    @WithParentName Info details();
                    Remote remote();
                    Optional<Archive> archive();
                    List<String> tags();
                    default String display() { return "local"; }
                }
                interface Common { String teamName(); }
                interface Info { String owner(); }
                interface Remote { String baseUrl(); }
                interface Archive { String path(); }
                """;
        String keys = """
                jobs.active=true
                jobs.team-name=payments
                %dev.jobs.owner=finance
                jobs.remote.base-url=https://example.test
                jobs.tags[0]=hourly
                quarkus.application.name=jobs
                """;
        ScanContext context = sample(code + "@@application.properties\n" + keys);
        assertThat(check(context)).isEmpty();
        assertThat(new UnusedConfigPropertyRule().checkContext(context)).isEmpty();
        assertThat(check(sample(code + "@@application.properties\n" + keys.replace("base-url", "baseUrl"))))
                .singleElement().satisfies(v -> assertThat(v.message()).contains("jobs.remote.base-url"));
    }

    @Test
    public void handlesNamingStrategiesAndCustomAnnotations() {
        String code = """
                @io.smallrye.config.ConfigMapping(prefix="api", namingStrategy=NamingStrategy.SNAKE_CASE,
                        beanStyleGetters=true)
                interface Api { int getReadTimeout(); }
                @other.ConfigMapping(prefix="wrong") interface Other { int limit(); }
                class Reader { @other.ConfigProperty(name="wrong.prop") String unrelated; }
                """;
        assertThat(check(sample(code + "@@application.properties\napi.read_timeout=20"))).isEmpty();
        assertThat(check(sample(code + "@@application.properties\napi.read-timeout=20"))).hasSize(1);
        assertThat(check(sample(code.replace("SNAKE_CASE", "VERBATIM")
                + "@@application.properties\napi.readTimeout=20"))).isEmpty();
    }

    @Test
    public void noFindingsWhenNoConfigurationIsAvailable() {
        assertThat(check(sample("class Jobs { @ConfigProperty(name=\"interval\") long interval; }"))).isEmpty();
    }

    private List<Violation> check(ScanContext context) {
        return new MissingMicroProfileConfigRule().checkContext(context);
    }
}
