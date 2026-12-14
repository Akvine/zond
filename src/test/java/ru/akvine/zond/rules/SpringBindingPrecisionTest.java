package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedConfigPropertyRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringBindingPrecisionTest {
    public record DeliveryOptions(int timeoutMs, int maxRetries) {
    }

    public List<Violation> check(String code, ConfigProperty... properties) {
        SourceFile source = RuleTests.parse(Path.of("Settings.java"), code);
        ConfigFile file = new ConfigFile(Path.of("application.properties"), List.of(properties));
        ScanContext context = new ScanContext(Path.of("."), List.of(source), List.of(file), List.of());
        return new UnusedConfigPropertyRule().checkContext(context);
    }

    public DeliveryOptions bind(String retriesKey) {
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of("delivery.timeout-ms", "1000",
                retriesKey, "5")));
        return binder.bind("delivery", DeliveryOptions.class).get();
    }

    @Test
    public void detectsTheTypoThatLeavesTheActualRecordComponentAtZero() {
        assertThat(bind("delivery.max-retires")).isEqualTo(new DeliveryOptions(1000, 0));
        assertThat(bind("delivery.max-retries")).isEqualTo(new DeliveryOptions(1000, 5));
        String model = """
                @ConfigurationProperties(prefix = "delivery")
                public record DeliveryOptions(int timeoutMs, int maxRetries) {}
                """;
        List<Violation> issues = check(model, new ConfigProperty("delivery.timeout-ms", "1000", 1),
                new ConfigProperty("delivery.max-retires", "5", 2));
        assertThat(issues).singleElement().satisfies(issue -> {
            assertThat(issue.ruleCode()).isEqualTo("jr:302");
            assertThat(issue.line()).isEqualTo(2);
            assertThat(issue.message()).contains("delivery.max-retires", "maxRetries");
        });
        assertThat(check(model, new ConfigProperty("delivery.max-retries", "5", 2))).isEmpty();
    }

    @Test
    public void checksNestedTypesAndIndexesWithoutInterpretingMapKeysAsMembers() {
        String model = """
                @ConfigurationProperties("delivery")
                class Delivery {
                    private List<Host> replicaServers;
                    private Map<String, String> labels;
                    public void setEnabled(boolean enabled) {}
                }
                record Host(int maxRetries, Duration timeout) {}
                """;
        List<Violation> issues = check(model,
                new ConfigProperty("delivery.replica-servers[0].max_retries", "3", 1),
                new ConfigProperty("delivery.replicaServers[0].timeout", "2s", 2),
                new ConfigProperty("delivery.replicaServers[0].max-retreis", "3", 3),
                new ConfigProperty("delivery.replicaServers[1].maxRetries", "sensitive_value", 4),
                new ConfigProperty("delivery.replicaServers[1].timeout", "two seconds", 5),
                new ConfigProperty("delivery.labels.custom.key", "free text", 6),
                new ConfigProperty("delivery.enabled", "yes", 7),
                new ConfigProperty("delivery.enabled", "${ENABLED}", 8),
                new ConfigProperty("delivery.enabled", "occasionally", 9));
        assertThat(issues).extracting(Violation::line).containsExactly(3, 4, 5, 9);
        assertThat(issues.get(1).message()).contains("int").doesNotContain("sensitive_value");
        assertThat(issues.get(1).errorLevel()).isEqualTo(ErrorLevel.MAJOR);
    }

    @Test
    public void mapKeysAreOpenButTheirDeclaredValueTypesRemainKnown() {
        String model = """
                import external.Duration;
                @ConfigurationProperties("delivery")
                record Options(Map<String, Host> nodes, Map<String, Integer> limits, Duration custom) {}
                record Host(Strategy strategy, int port) {}
                enum Strategy { ROUND_ROBIN, FIRST }
                """;
        assertThat(check(model,
                new ConfigProperty("delivery.nodes.west.strategy", "round-robin", 1),
                new ConfigProperty("delivery.nodes.some-server.port", "123", 2),
                new ConfigProperty("delivery.nodes.zone.portt", "456", 3),
                new ConfigProperty("delivery.nodes.west.strategy", "unknown", 4),
                new ConfigProperty("delivery.limits.serviceA", "not a number", 5),
                new ConfigProperty("delivery.custom", "infinity", 6)))
                .extracting(Violation::line).containsExactly(3, 4, 5);
    }

    @Test
    public void respectsAlternativeConsumersAndAmbiguousSchemas() {
        String model = """
                @ConfigurationProperties("delivery")
                record Options(@Name("try-limit") long retries) {}
                class Client { @Value("${delivery.topic}") String topic; }
                @ConfigurationProperties("shared") record A(int first) {}
                @ConfigurationProperties("shared") record B(int other) {}
                """;
        assertThat(check(model, new ConfigProperty("delivery.topic", "alerts", 1),
                new ConfigProperty("delivery.try_limit", "6", 2),
                new ConfigProperty("shared.other", "4", 3))).isEmpty();
    }
}
