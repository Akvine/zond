package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ConfigurationConstraintViolationRule;
import ru.akvine.zond.rules.logical.DisabledConfigurationValidationRule;
import ru.akvine.zond.rules.logical.MissingNestedConfigurationValidationRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class ConfigurationValidationPrecisionTest {
    private static final String LIMITS = """
            import org.springframework.boot.context.properties.ConfigurationProperties;
            import org.springframework.validation.annotation.Validated;
            import jakarta.validation.constraints.*;
            import jakarta.validation.Valid;
            @Validated
            @ConfigurationProperties(prefix="delivery")
            record Settings(CONSTRAINT TYPE maxRetries) {}
            """;
    private static final String NESTED = """
            @Validated @ConfigurationProperties("delivery")
            record Options(Target target, @Valid List<Limit> limits, Map<String, @Valid Limit> regions) {}
            record Target(@Min(1) int retries) {}
            record Limit(@Positive long ttl) {}
            """;

    @TempDir
    public Path folder;

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            @Min(5) | int | 4 | 5
            @Max(10) | long | 0xA1 | 0xA
            @Positive | Integer | 0 | 1
            @Negative | BigDecimal | 0.0000 | -0.0001
            @DecimalMin(value="1.001", inclusive=false) | BigDecimal | 1.001 | 1.00101
            @DecimalMax("1.2") | String | 1.21 | 1.20
            @Min(4) | String | text | 12
            @Digits(integer=2,fraction=2) | BigDecimal | 1.230 | 1.23
            @Size(min=2,max=6) | String | A | Abcd
            @AssertTrue | Boolean | off | yes
            @AssertFalse | boolean | on | false
            """)
    public void checksConvertedValuesAtTheCorrectLine(String constraint, String type, String rejected, String allowed) {
        String code = LIMITS.replace("CONSTRAINT", constraint).replace("TYPE", type);
        String properties = "other.key=v\ndelivery.max-retries=";
        assertThat(values(sample(code + "@@application.properties\n" + properties + rejected)))
                .singleElement().satisfies(finding -> {
                    assertThat(finding.line()).isEqualTo(2);
                    assertThat(finding.message()).contains("delivery.max-retries", "Settings");
                });
        assertThat(values(sample(code + "@@application.properties\n" + properties + allowed))).isEmpty();
    }

    @Test
    public void detectsEmptyStringsButDoesNotDiscloseValuesOrInventUnresolvedValues() {
        String code = LIMITS.replace("CONSTRAINT", "@NotBlank").replace("TYPE", "String");
        assertThat(values(sample(code + "@@application.properties\ndelivery.maxRetries="))).hasSize(1);
        String limit = code.replace("@NotBlank", "@Size(max=3)");
        assertThat(values(sample(limit + "@@application.properties\ndelivery.maxRetries=hidden-token")))
                .singleElement().satisfies(v -> assertThat(v.message()).doesNotContain("hidden-token"));
        for (String value : List.of("${COUNT:abc}", "#{value}", "{cipher}123", "ENC(secret)")) {
            assertThat(values(sample(limit + "@@application.properties\ndelivery.maxRetries=" + value))).isEmpty();
        }
    }

    @Test
    public void validationOnConfigurationClassOrItsFactoryIsRespected() {
        String bean = """
                class Factory {
                    @Bean @ConfigurationProperties(prefix="pool")
                    public Pool pool() { return new Pool(); }
                }
                class Pool {
                    @Positive private int size;
                    public void setSize(int size) { this.size = size; }
                }
                @@application.properties
                pool.size=-1
                """;
        DisabledConfigurationValidationRule roots = new DisabledConfigurationValidationRule();
        assertThat(roots.checkContext(sample(bean))).hasSize(1);
        assertThat(values(sample(bean))).isEmpty();
        String enabled = bean.replace("@Bean", "@Validated @Bean");
        assertThat(roots.checkContext(sample(enabled))).isEmpty();
        assertThat(values(sample(enabled))).hasSize(1);
        assertThat(values(sample(bean.replace("class Pool", "@Validated class Pool")))).hasSize(1);
    }

    @Test
    public void classFieldsAndGetterConstraintsStayVisibleWhenASetterIsDeclared() {
        String project = """
                @Validated @ConfigurationProperties(prefix="queue")
                class QueueSettings {
                    private int capacity;
                    @Min(4) public int getCapacity() { return capacity; }
                    public void setCapacity(int capacity) { this.capacity = capacity; }
                }
                @@application.properties
                queue.capacity=3
                """;
        assertThat(values(sample(project))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2.7.0", "3.3.8", "3.4.0", "3.5.0", "4.0.8"})
    public void cascadeDependsOnTheBootVersion(String version) {
        ScanContext context = nested(version, NESTED);
        boolean automatic = version.startsWith("2") || version.startsWith("3.3");
        assertThat(cascades(context)).hasSize(automatic ? 0 : 1);
        assertThat(values(context)).hasSize(automatic ? 3 : 2);
        ScanContext explicit = nested(version, NESTED.replace("Target target", "@Valid Target target"));
        assertThat(cascades(explicit)).isEmpty();
        assertThat(values(explicit)).hasSize(3);
    }

    @Test
    public void skipsVersionDependentClaimWhenBootVersionIsNotKnown() {
        ScanContext context = nested("external", NESTED);
        assertThat(cascades(context)).isEmpty();
        assertThat(values(context)).hasSize(2);
    }

    @Test
    public void rejectsForeignAnnotationsNamedLikeValidationAndIgnoresGroups() {
        String code = LIMITS.replace("CONSTRAINT", "@Min(2)").replace("TYPE", "int")
                + "@@application.properties\ndelivery.maxRetries=0";
        for (String ignored : List.of(code.replace("@Min", "@vendor.Min"),
                code.replace("@Min(2)", "@Min(value=2, groups=Advanced.class)"),
                code.replace("@Validated", "@Validated(Advanced.class)"),
                code.replace("@ConfigurationProperties", "@other.ConfigurationProperties"),
                code.replace("@Validated", "@Validated @ConditionalOnProperty(name=\"active\", havingValue=\"true\")")
                        + "\nactive=false")) {
            assertThat(values(sample(ignored))).as(ignored).isEmpty();
        }
    }

    @Test
    public void recursiveModelDoesNotLoopOrLoseAnIndependentSibling() {
        String source = """
                @ConfigurationProperties("root") @Validated
                record Root(@Valid Link first, Limit size) {}
                record Link(@Valid Link next) {}
                record Limit(@Min(1) int bound) {}
                """;
        assertThat(cascades(nested("4.1.1", source))).hasSize(1);
    }

    @Test
    public void bindsYamlAndProfileOverridesFromActualFiles() {
        ProjectFixture app = new ProjectFixture(folder)
                .source("Settings.java", LIMITS.replace("CONSTRAINT", "@Min(1)").replace("TYPE", "int"))
                .write("src/main/resources/application.yml", "delivery:\n  max-retries: 1\n")
                .write("src/main/resources/application-prod.yaml", "delivery:\n  max-retries: 0\n");
        assertThat(app.lines(new ConfigurationConstraintViolationRule())).containsExactly("application-prod.yaml:2");
    }

    private ScanContext nested(String version, String source) {
        return sample(source + "@@build.gradle\nplugins { id 'org.springframework.boot' version '" + version + "' }"
                + "\n@@application.properties\ndelivery.target.retries=0\ndelivery.limits[0].ttl=-1"
                + "\ndelivery.regions.eu.ttl=0");
    }

    private List<Violation> values(ScanContext context) {
        return new ConfigurationConstraintViolationRule().checkContext(context);
    }

    private List<Violation> cascades(ScanContext context) {
        return new MissingNestedConfigurationValidationRule().checkContext(context);
    }
}
