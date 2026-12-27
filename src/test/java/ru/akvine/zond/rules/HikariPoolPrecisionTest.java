package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.resources.AdjustedHikariParameterRule;
import ru.akvine.zond.rules.resources.ConflictingHikariLimitsRule;
import ru.akvine.zond.rules.resources.RejectedHikariParameterRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class HikariPoolPrecisionTest {
    private static final String PREFIX = "spring.datasource.hikari.";

    @TempDir
    public Path folder;

    @ParameterizedTest
    @CsvSource({"maximum-pool-size,0,1", "minimum-idle,-1,0", "idleTimeout,-1,0",
            "connectionTimeout,249,250", "validationTimeout,249,250", "validationTimeout,0,500"})
    public void enforcesSetterBoundaries(String key, String invalid, String legal) {
        assertThat(rejected(key + "=" + invalid)).hasSize(1);
        assertThat(rejected(key + "=" + legal)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"connection-timeout=0", "minimumIdle=0", "idleTimeout=0", "maxLifetime=0",
            "keepalive-time=0", "leak-detection-threshold=0", "validation-timeout=${EXTERNAL_SETTING:1000}"})
    public void acceptsSpecialOrUnknownValues(String setting) {
        assertThat(rejected(setting)).isEmpty();
        assertThat(adjusted(setting)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"maxLifetime,29999,30000", "keepaliveTime,29999,30000", "keepaliveTime,60000,59999",
            "leakDetectionThreshold,1999,2000", "leakDetectionThreshold,60001,60000",
            "idleTimeout,9999,10000", "idleTimeout,59001,59000", "minimumIdle,9,8"})
    public void validationAdjustsSettingsThatMayPassSetters(String key, String ignored, String legal) {
        String prelude = "maximumPoolSize=8\n" + (key.equals("minimumIdle") ? "" : "minimumIdle=2\n")
                + (key.equals("maxLifetime") ? "" : "maxLifetime=60000\n");
        assertThat(adjusted(prelude + key + "=" + ignored)).hasSize(1);
        assertThat(adjusted(prelude + key + "=" + legal)).isEmpty();
        assertThat(rejected(prelude + key + "=" + ignored)).isEmpty();
    }

    @Test
    public void fixedSizeAndTimeoutRecommendationsAreNotStartupFailures() {
        String spec = "maximumPoolSize=5\nminimumIdle=5\nidleTimeout=30000\nconnectionTimeout=2000\nvalidationTimeout=2000";
        assertThat(rejected(spec)).isEmpty();
        assertThat(adjusted(spec)).isEmpty();
        assertThat(check(new ConflictingHikariLimitsRule(), spec)).hasSize(2);
        String corrected = spec.replace("minimumIdle=5", "minimumIdle=4").replace("validationTimeout=2000", "validationTimeout=500");
        assertThat(check(new ConflictingHikariLimitsRule(), corrected)).isEmpty();
    }

    @Test
    public void appliesProfileOverridesWithoutInventingCrossProfileConflicts() {
        ProjectFixture app = new ProjectFixture(folder)
                .write("src/main/resources/application.yml",
                        "spring:\n  datasource:\n    hikari:\n      max-lifetime: 90000\n      keepalive-time: 45000\n")
                .write("src/main/resources/application-prod.properties", PREFIX + "max-lifetime=40000")
                .write("src/main/resources/application-dev.properties", PREFIX + "keepaliveTime=50000")
                .write("another/src/main/resources/application.properties", PREFIX + "maxLifetime=30000");
        assertThat(app.lines(new AdjustedHikariParameterRule())).containsExactly("application-prod.properties:1");
    }

    @Test
    public void infersIndependentNamedPoolPrefixesFromFactoryMethods() {
        String code = """
                @Configuration class DataSources {
                    @Bean @ConfigurationProperties("sales.pool")
                    public HikariDataSource sales() { return new HikariDataSource(); }
                    @Bean @ConfigurationProperties("reports.pool")
                    public HikariConfig reports() { return new HikariConfig(); }
                }
                """;
        String mixed = "sales.pool.maxLifetime=45000\nreports.pool.keepaliveTime=60000";
        AdjustedHikariParameterRule rule = new AdjustedHikariParameterRule();
        assertThat(rule.checkContext(sample(code + "@@application.properties\n" + mixed))).isEmpty();
        assertThat(rule.checkContext(sample(code + "@@application.properties\n" + mixed + "\nsales.pool.keepaliveTime=50000")))
                .hasSize(1);
    }

    @Test
    public void distinguishesPoolInstancesAndReassignmentsInCode() {
        String code = """
                class Setup {
                    public HikariConfig create(long value) {
                        HikariConfig accounts = new HikariConfig();
                        HikariConfig reports = new HikariConfig();
                        accounts.setMaxLifetime(Duration.ofSeconds(60).toMillis());
                        HikariConfig alias = accounts;
                        reports.setKeepaliveTime(61000);
                        alias.setKeepaliveTime(61000);
                        return accounts;
                    }
                }
                """;
        AdjustedHikariParameterRule rule = new AdjustedHikariParameterRule();
        assertThat(rule.checkContext(sample(code))).extracting(Violation::line).containsExactly(8);
        assertThat(rule.checkContext(sample(code.replace("return accounts;", "accounts.setKeepaliveTime(value); return accounts;"))))
                .isEmpty();
        assertThat(rule.checkContext(sample(code.replace("alias.setKeepaliveTime(61000);", "")))).isEmpty();
    }

    @Test
    public void honorsExplicitSelectionOfAnotherPoolImplementation() {
        String code = "@@application.properties\nspring.datasource.type=org.apache.tomcat.jdbc.pool.DataSource\n"
                + PREFIX + "maximum-pool-size=0";
        assertThat(new RejectedHikariParameterRule().checkContext(sample(code))).isEmpty();
    }

    private List<Violation> rejected(String spec) {
        return check(new RejectedHikariParameterRule(), spec);
    }

    private List<Violation> adjusted(String spec) {
        return check(new AdjustedHikariParameterRule(), spec);
    }

    private List<Violation> check(EnterpriseRule rule, String spec) {
        return rule.checkContext(sample("@@application.properties\n" + PREFIX + spec.replace("\n", "\n" + PREFIX)));
    }
}
