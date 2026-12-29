package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.ModuleClasspath;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedConfigPropertyRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class SettingsModulePrecisionTest {
    @TempDir
    public Path folder;

    public ProjectFixture services() {
        return new ProjectFixture(folder)
                .write("inventory/pom.xml", "<project/>")
                .write("delivery/pom.xml", "<project/>")
                .write("common/pom.xml", "<project/>")
                .source(folder.resolve("inventory/Inventory.java").toString(), "@SpringBootApplication class Inventory {}")
                .source(folder.resolve("delivery/Delivery.java").toString(), "@SpringBootApplication class Delivery {}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "class Client { @Value(\"${orders.route.limit}\") int limit; }",
            "class Client { Environment env; public String limit(String id) { return env.getProperty(\"orders.\"+id+\".limit\"); } }",
            "@ConditionalOnProperty(prefix=\"orders.route\", name=\"limit\") class Client {}",
            "@ConfigurationProperties(\"orders.route\") record Params(int limit) {}",
            "class Client { public void read(Environment env) { Binder.get(env).bind(\"orders.route\", Bindable.mapOf(String.class, Integer.class)); } }"
    })
    public void aConsumerInAnotherApplicationCannotHideAnUnusedSetting(String reader) {
        ProjectFixture app = services()
                .source(folder.resolve("inventory/Client.java").toString(), reader)
                .write("inventory/application.properties", "orders.route.limit=1")
                .write("delivery/application.properties", "orders.route.limit=5");
        assertThat(app.check(new UnusedConfigPropertyRule())).singleElement().satisfies(issue -> {
            assertThat(issue.file().toString()).contains("delivery");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
    }

    @Test
    public void oneApplicationDoesNotImposeItsValueTypeOnTheOther() {
        ProjectFixture app = services()
                .source(folder.resolve("inventory/Opts.java").toString(),
                        "@ConfigurationProperties(\"orders\") record Opts(int route) {}")
                .source(folder.resolve("delivery/Consumer.java").toString(),
                        "class Consumer { @Value(\"${orders.route}\") String route; }")
                .write("inventory/application.properties", "orders.route=12")
                .write("delivery/application.properties", "orders.route=express");
        assertThat(app.check(new UnusedConfigPropertyRule())).isEmpty();
    }

    @Test
    public void duplicatePropertiesAreReportedOncePerApplicationEvenAcrossProfiles() {
        ProjectFixture app = services()
                .write("inventory/application.properties", "order.old=first")
                .write("inventory/application-test.properties", "order.old=second")
                .write("delivery/application.properties", "order.old=third");
        List<Violation> findings = app.check(new UnusedConfigPropertyRule());
        assertThat(findings).hasSize(2).allMatch(issue -> issue.file().toString().endsWith("application.properties"));
        assertThat(findings).allMatch(issue -> issue.errorLevel() == ErrorLevel.INFO);
    }

    @Test
    public void sharedLibraryAndApplicationMayReadEachOthersSettings() {
        ProjectFixture app = services()
                .source(folder.resolve("common/Base.java").toString(),
                        "class Base { @Value(\"${orders.shared}\") String shared; }")
                .source(folder.resolve("inventory/Reader.java").toString(),
                        "class Reader { @Value(\"${orders.catalog}\") String catalog; }")
                .write("inventory/application.properties", "orders.shared=1")
                .write("delivery/application.properties", "orders.shared=2")
                .write("common/application.properties", "orders.catalog=default");
        assertThat(app.check(new UnusedConfigPropertyRule())).isEmpty();
    }

    @Test
    public void aRunnableModuleOnTheActualClasspathCanSupplyConsumers() {
        ProjectFixture app = services()
                .source(folder.resolve("inventory/Reader.java").toString(),
                        "class Reader { @Value(\"${orders.endpoint}\") String endpoint; }")
                .write("delivery/application.properties", "orders.endpoint=shared\norders.unused=2\n");
        ScanContext context = app.context();
        Path inventory = folder.resolve("inventory");
        ModuleClasspath.Scope delivery = new ModuleClasspath.Scope(List.of(), List.of(inventory), Set.of());
        ModuleClasspath.Scope producer = new ModuleClasspath.Scope(List.of(), List.of(), Set.of());
        ModuleClasspath classpath = new ModuleClasspath(Map.of(folder.resolve("delivery"), delivery, inventory, producer));
        new FileSystemSourceLoader().attachModules(context.sources(), classpath, List.of());
        assertThat(new UnusedConfigPropertyRule().checkContext(context)).singleElement()
                .satisfies(issue -> assertThat(issue.line()).isEqualTo(2));
    }

    @Test
    public void placeholderReferencesAreScopedToTheFileThatContainsThem() {
        ProjectFixture app = services()
                .source(folder.resolve("inventory/Reader.java").toString(),
                        "class Reader { @Value(\"${orders.endpoint}\") String endpoint; }")
                .write("inventory/application.properties", "orders.host=demo\norders.endpoint=${orders.host}\n")
                .write("delivery/application.properties", "orders.host=unused\n");
        assertThat(app.check(new UnusedConfigPropertyRule())).singleElement()
                .satisfies(issue -> assertThat(issue.file().toString()).contains("delivery"));
    }
}
