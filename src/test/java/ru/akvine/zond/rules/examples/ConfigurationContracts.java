package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;
import java.util.Map;

public final class ConfigurationContracts {
    private ConfigurationContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(745, """
                        import jakarta.validation.constraints.*;
                        import org.springframework.boot.context.properties.ConfigurationProperties;
                        import org.springframework.validation.annotation.Validated;
                        @ConfigurationProperties("inventory")
                        record Limits(@Positive int capacity) {}
                        """,
                        "@ConfigurationProperties(\"inventory\")", "@Validated @ConfigurationProperties(\"inventory\")"),
                new RuleExample(746,
                        Map.of("src/main/java/Delivery.java", """
                        import org.springframework.boot.context.properties.ConfigurationProperties;
                        import org.springframework.validation.annotation.Validated;
                        import jakarta.validation.Valid;
                        import jakarta.validation.constraints.*;
                        @Validated @ConfigurationProperties("delivery")
                        record Delivery(String name, Endpoint target) {}
                        record Endpoint(@Min(1) int retries) {}
                        """, "build.gradle", "plugins { id 'org.springframework.boot' version '3.5.0' }"),
                        Map.of("src/main/java/Delivery.java", """
                        import org.springframework.boot.context.properties.ConfigurationProperties;
                        import org.springframework.validation.annotation.Validated;
                        import jakarta.validation.Valid;
                        import jakarta.validation.constraints.*;
                        @Validated @ConfigurationProperties("delivery")
                        record Delivery(String name, @Valid Endpoint target) {}
                        record Endpoint(@Min(1) int retries) {}
                        """, "build.gradle", "plugins { id 'org.springframework.boot' version '3.5.0' }")),
                new RuleExample(747,
                        Map.of("src/main/java/Delivery.java", """
                        import org.springframework.boot.context.properties.ConfigurationProperties;
                        import org.springframework.validation.annotation.Validated;
                        import jakarta.validation.Valid;
                        import jakarta.validation.constraints.*;
                        @Validated @ConfigurationProperties("delivery")
                        record Delivery(String name, @Valid Endpoint target) {}
                        record Endpoint(@Min(1) int retries) {}
                        """, "src/main/resources/application.yml", """
                        delivery:
                          target:
                            retries: 0
                        """),
                        Map.of("src/main/java/Delivery.java", """
                        import org.springframework.boot.context.properties.ConfigurationProperties;
                        import org.springframework.validation.annotation.Validated;
                        import jakarta.validation.Valid;
                        import jakarta.validation.constraints.*;
                        @Validated @ConfigurationProperties("delivery")
                        record Delivery(String name, @Valid Endpoint target) {}
                        record Endpoint(@Min(1) int retries) {}
                        """, "src/main/resources/application.yml", """
                        delivery:
                          target:
                            retries: 1
                        """)),
                new RuleExample(748,
                        Map.of("src/main/java/Forecast.java", """
                        import io.smallrye.config.ConfigMapping;

                        @ConfigMapping(prefix="forecast")
                        public interface Forecast {
                            int retryCount();
                            String region();
                        }
                        """, "src/main/resources/META-INF/microprofile-config.properties", "forecast.region=eu"),
                        Map.of("src/main/java/Forecast.java", """
                        import io.smallrye.config.ConfigMapping;

                        @ConfigMapping(prefix="forecast")
                        public interface Forecast {
                            int retryCount();
                            String region();
                        }
                        """, "src/main/resources/META-INF/microprofile-config.properties", """
                        forecast.region=eu
                        forecast.retry-count=2
                        """)),
                file(749,
                        "src/main/resources/application.properties",
                        "spring.datasource.hikari.validation-timeout=249",
                        "spring.datasource.hikari.validation-timeout=250"),
                file(750,
                        "src/main/resources/application.yml",
                        """
                        spring:
                          datasource:
                            hikari:
                              keepalive-time: 60000
                              max-lifetime: 60000
                        """,
                        """
                        spring:
                          datasource:
                            hikari:
                              keepalive-time: 30000
                              max-lifetime: 60000
                        """),
                change(751, """
                        import com.zaxxer.hikari.HikariConfig;
                        class Connections {
                            public HikariConfig settings() {
                                HikariConfig pool = new HikariConfig();
                                pool.setConnectionTimeout(1500);
                                pool.setValidationTimeout(2000);
                                return pool;
                            }
                        }
                        """,
                        "setValidationTimeout(2000)", "setValidationTimeout(500)"));
    }
}
