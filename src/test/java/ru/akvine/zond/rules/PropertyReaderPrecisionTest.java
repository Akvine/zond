package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ModuleClasspath;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedConfigPropertyRule;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

public class PropertyReaderPrecisionTest {
    private final UnusedConfigPropertyRule rule = new UnusedConfigPropertyRule();

    @TempDir
    public Path folder;

    @Test
    public void matchesDynamicSegmentWithoutSuppressingAdjacentProperties() {
        ProjectFixture app = new ProjectFixture(folder)
                .source("Config.java", """
                        class Config {
                            static final String PREFIX = "shop.tenants.";
                            Environment env;
                            String tenant(String id) { return env.getRequiredProperty(PREFIX + id); }
                            boolean has(String id) { return env.containsProperty("shop.clients." + id + ".limit"); }
                            String name() { return env.getProperty("shop.title.text"); }
                        }
                        """)
                .write("application.properties", """
                        shop.tenants.red=1
                        shop.tenants.blue=2
                        shop.tenants.blue.unknown=3
                        shop.clients.demo.limit=4
                        shop.clients.demo.limi=5
                        shop.title=6
                        shop.title.text=7
                        """);
        assertThat(app.check(rule)).extracting(Violation::line).containsExactly(3, 5, 6);
    }

    @Test
    public void followsDelegatedKeyByParameterPositionAndBinderMapByPrefix() {
        ProjectFixture app = new ProjectFixture(folder)
                .source("Config.java", """
                        import java.util.Properties;
                        import org.springframework.boot.context.properties.bind.Binder;
                        import org.springframework.boot.context.properties.bind.Bindable;
                        class Config {
                            static final String URL = "endpoint.url";
                            PropertiesAdapter adapter;
                            void connect(String key, Environment environment) {
                                String computed = Config.URL + "." + key.toUpperCase();
                                adapter.getProperty(key, computed);
                                Binder.get(environment).bind("status.metrics", Bindable.mapOf(String.class, String.class));
                            }
                        }
                        class PropertiesAdapter {
                            String getProperty(String tenant, String name) {
                                Properties settings = load(tenant);
                                return settings.getProperty(name);
                            }
                        }
                        """)
                .write("application.properties", """
                        endpoint.url.a=1
                        endpoint.url.b=2
                        endpoint.urls.a=3
                        status.metrics.http.response.time=4
                        status.metricsAll.http=5
                        """);
        assertThat(app.check(rule)).extracting(Violation::line).containsExactly(3, 5);
    }

    @Test
    public void conditionSelectsOnlyTheNamedProperties() {
        ProjectFixture app = new ProjectFixture(folder)
                .source("Config.java", """
                        @ConditionalOnProperty(prefix = "feature.flags", name = {"alpha", "beta"})
                        class Config { String category = "other.flags"; }
                        """)
                .write("application.properties", """
                        feature.flags.alpha=true
                        feature.flags.beta=false
                        feature.flags.bet=true
                        other.flags.beta=true
                        """);
        assertThat(app.check(rule)).extracting(Violation::line).containsExactly(3, 4);
    }

    @Test
    public void sharedLibraryPrefixIgnoresOnlyRecognizedNames() throws IOException {
        Path jar = library("""
                {"groups":[{"name":"module.group"}],
                 "properties":[{"name":"module.en-abled","type":"java.lang.Boolean","defaultValue":{"name":"module.fake"}}],
                 "hints":[{"name":"module.hint"}]}
                """, """
                {"properties":[{"name":"module.base-dn","type":"java.lang.String"}]}
                """);
        source(folder);
        List<SourceFile> code = new FileSystemSourceLoader().load(folder, file -> true, List.of(jar), 1).sources();
        ScanContext context = new ScanContext(folder, code, List.of(settings(folder)), List.of());
        assertThat(rule.checkContext(context)).extracting(Violation::line).containsExactly(3, 4, 5, 6, 7);
    }

    @Test
    public void ignoresDamagedOrEstimatedMetadataAndKeepsModulesSeparate() throws IOException {
        Path jar = library("{\"properties\":[{\"name\":\"module.fake\"},", """
                {"properties":[{"name":"module.enabled"},{"name":"module.base-dn"}]}
                """);
        Path first = folder.resolve("first");
        Path second = folder.resolve("second");
        source(first);
        source(second);
        ModuleClasspath modules = new ModuleClasspath(Map.of(
                first, new ModuleClasspath.Scope(List.of(jar), List.of(), Set.of()),
                second, new ModuleClasspath.Scope(List.of(jar), List.of(), Set.of(jar))));
        List<SourceFile> code = new FileSystemSourceLoader().load(folder, file -> true, List.of(), 2, modules).sources();
        ScanContext context = new ScanContext(folder, code, List.of(settings(first), settings(second)), List.of());
        assertThat(rule.checkContext(context)).filteredOn(issue -> issue.line() <= 2)
                .extracting(Violation::file).containsOnly(settings(second).path()).hasSize(2);
        assertThat(rule.checkContext(context)).filteredOn(issue -> issue.line() == 5).isNotEmpty();
    }

    @Test
    public void dotsSeparateSegmentsEvenWhenCamelCaseWouldBind() {
        Binder binder = new Binder(new MapConfigurationPropertySource(
                Map.of("pool.threads.count", "3", "pool.queue-capacity", "5")));
        assertThat(binder.bind("pool", Pool.class).get()).isEqualTo(new Pool(0, 5));
        ProjectFixture app = new ProjectFixture(folder)
                .source("Pool.java", "@ConfigurationProperties(\"pool\") record Pool(int threadsCount, int queueCapacity) {}")
                .write("application.properties", "pool.threads.count=3\npool.queue-capacity=5\n");
        assertThat(app.check(rule)).extracting(Violation::line).containsExactly(1);
    }

    public record Pool(int threadsCount, int queueCapacity) {
    }

    private ConfigFile settings(Path root) {
        return new ConfigFile(root.resolve("application.properties"), List.of(
                new ConfigProperty("module.enabled", "true", 1),
                new ConfigProperty("module.baseDn", "example", 2),
                new ConfigProperty("module.enabledd", "true", 3),
                new ConfigProperty("module.group", "group", 4),
                new ConfigProperty("module.fake", "fake", 5),
                new ConfigProperty("module.hint", "hint", 6),
                new ConfigProperty("module.local", "wrong", 7)));
    }

    private void source(Path root) throws IOException {
        Files.createDirectories(root);
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        Files.writeString(root.resolve("Config.java"), """
                package %s;
                @ConfigurationProperties("module") record Config(int local) {}
                """.formatted(root.getFileName().toString().equals("second") ? "second" : "first"));
    }

    private Path library(String metadata, String additional) throws IOException {
        Path jar = folder.resolve("library.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (Map.Entry<String, String> entry : Map.of("", metadata, "additional-", additional).entrySet()) {
                out.putNextEntry(new JarEntry("META-INF/" + entry.getKey() + "spring-configuration-metadata.json"));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return jar;
    }

    @Test
    public void distinguishesLiteralTextKeysAndDefaultArguments() {
        ProjectFixture app = new ProjectFixture(folder)
                .source("Config.java", """
                        import org.springframework.beans.factory.annotation.Value;
                        import org.springframework.core.env.Environment;
                        import java.util.Properties;
                        class Config {
                            @Value("shop.literal") String literal;
                            @Value("${shop.required}") String required;
                            @Value("${shop.primary:shop.default}") String defaultText;
                            @Value("${shop.optional:${shop.reserve}}") String fallback;
                            public String fromSpring(Environment env) {
                                return env.getProperty("shop.fee-limit", "shop.fee-default");
                            }
                            public String fromJdk(Properties props) {
                                return props.getProperty("shop.max-retries");
                            }
                        }
                        """)
                .write("application.properties", """
                        shop.literal=unused
                        shop.required=specified
                        shop.primary=specified
                        shop.default=unused
                        shop.reserve=specified
                        shop.feeLimit=5
                        shop.fee-default=unused
                        shop.maxRetries=unused
                        shop.max-retries=3
                        """);
        assertThat(app.check(rule)).extracting(Violation::line).containsExactly(1, 4, 7, 8);
    }

    @Test
    public void treatsConditionsAsCompleteKeysAndConfigurationValuesAsData() {
        ProjectFixture app = new ProjectFixture(folder)
                .source("Settings.java", """
                        @ConditionalOnProperty(prefix = "shop", name = "active", havingValue = "shop.status")
                        class Settings {
                            @Value("${shop.caption}") String caption;
                            @Value("${shop.message}") String message;
                            @Value("${shop.maxCount:3}") String count;
                        }
                        """)
                .write("application.properties", """
                        shop.active=true
                        shop.status=unused
                        shop.caption=shop.title
                        shop.title=unused
                        shop.message=title ${shop.suffix}
                        shop.suffix=used
                        shop.max-count=unused
                        debug=true
                        trace=true
                        debugger.client=unused
                        traceability.client=unused
                        """);
        assertThat(app.check(rule)).extracting(Violation::line).containsExactly(2, 4, 7, 10, 11);
    }
}
