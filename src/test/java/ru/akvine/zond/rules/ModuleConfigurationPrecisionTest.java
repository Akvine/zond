package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.codesmell.ValueWithoutDefaultRule;
import ru.akvine.zond.rules.logical.MissingConfigPropertyRule;
import ru.akvine.zond.rules.support.Modules;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class ModuleConfigurationPrecisionTest {
    private static final String SHARED = """
            package market.shared;
            @Configuration
            public class GatewaySettings {
                @Value("${gateway.timeout}") private int timeout;
            }
            """;
    private static final String FIRST = """
            package market;
            @SpringBootApplication public class Orders {}
            """;
    private static final String SECOND = """
            package catalog;
            @SpringBootApplication public class Catalog {}
            """;

    @TempDir
    public Path folder;

    @Test
    public void testContextDoesNotIsolateLibraryFromApplicationsThatSupplyConfiguration() {
        ProjectFixture app = apps()
                .source(path("shared/src/main/java/GatewaySettings.java"), SHARED)
                .source(path("shared/src/test/java/Boot.java"), "@EnableAutoConfiguration class Boot {}")
                .source(path("shared/src/integrationTest/java/Integration.java"),
                        "@SpringBootApplication class Integration {}")
                .write("shared/pom.xml", "<project/>")
                .write("orders/src/main/resources/application.properties", "gateway.timeout=1200");
        ScanContext context = app.context();
        Modules modules = Modules.of(context.sources());
        assertThat(modules.hasSeveralApplications()).isTrue();
        assertThat(modules.isApplication(folder.resolve("shared"))).isFalse();
        assertThat(new MissingConfigPropertyRule().checkContext(context)).isEmpty();
    }

    @Test
    public void separateApplicationWithSameKeyCannotSupplyARequiredSetting() {
        ProjectFixture app = apps()
                .source(path("orders/src/main/java/GatewaySettings.java"), SHARED)
                .write("catalog/src/main/resources/application.yml", "gateway:\n  timeout: 1200\n")
                .write("orders/src/main/resources/application.properties", "orders.enabled=true");
        assertThat(app.lines(new MissingConfigPropertyRule())).containsExactly("GatewaySettings.java:4");
    }

    @Test
    public void testComponentScanIsNotEvidenceThatAProductionBeanIsUsed() {
        ProjectFixture app = apps()
                .source(path("catalog/src/test/java/Fixture.java"), "@ComponentScan(\"other\") class Fixture {}")
                .source(path("shared/src/main/java/GatewaySettings.java"), SHARED.replace("market.shared", "other"))
                .write("orders/src/main/resources/application.properties", "orders.enabled=true");
        assertThat(app.lines(new MissingConfigPropertyRule())).isEmpty();
    }

    @Test
    public void baseSettingsFromAnotherApplicationCannotCoverAProfileSpecificRead() {
        ProjectFixture app = apps()
                .source(path("orders/src/main/java/GatewaySettings.java"), SHARED)
                .write("catalog/src/main/resources/application.yml", "gateway:\n  timeout: 1200\n")
                .write("orders/src/main/resources/application-prod.properties", "gateway.timeout=1100");
        assertThat(app.lines(new MissingConfigPropertyRule())).isEmpty();
        assertThat(app.lines(new ValueWithoutDefaultRule())).containsExactly("GatewaySettings.java:4");
    }

    private ProjectFixture apps() {
        return new ProjectFixture(folder)
                .write("orders/build.gradle", "plugins { id 'java' }")
                .source(path("orders/src/main/java/Orders.java"), FIRST)
                .write("catalog/build.gradle.kts", "plugins { java }")
                .source(path("catalog/src/main/java/Catalog.java"), SECOND);
    }

    private String path(String relative) {
        return folder.resolve(relative).toString();
    }
}
