package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IncompatibleCorsConfigurationRule;
import ru.akvine.zond.rules.security.CorsAllowAllRule;
import ru.akvine.zond.rules.support.SpringConditions;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class CorsPolicyPrecisionTest {
    private final CorsAllowAllRule open = new CorsAllowAllRule();
    private final IncompatibleCorsConfigurationRule invalid = new IncompatibleCorsConfigurationRule();

    private static String settings(String body) {
        return """
                import java.util.*;
                import org.springframework.web.cors.CorsConfiguration;
                import org.springframework.web.servlet.config.annotation.*;
                class Options {
                    static final String ALL = "*";
                    public void configure(CorsRegistry registry, boolean restricted) {
                        %s
                    }
                }
                """.formatted(body);
    }

    @Test
    public void doesNotTransferCredentialsBetweenMappings() {
        String code = settings("""
                registry.addMapping("/news").allowedOrigins("*");
                registry.addMapping("/docs").allowedOrigins("https://docs.example").allowCredentials(true);
                registry.addMapping("/users").allowedOriginPatterns(ALL).allowCredentials(true);
                """);
        assertThat(RuleTests.check(open, code)).extracting(Violation::confidence)
                .containsExactly(Confidence.SUSPICION, Confidence.CONFIRMED);
        assertThat(RuleTests.check(invalid, code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"allowCredentials", "allowPrivateNetwork"})
    public void distinguishesConfigurationRejectedBySpringFromOpenAccess(String flag) {
        String code = settings("""
                registry.addMapping("/implicit").%1$s(true);
                registry.addMapping("/explicit").allowedOrigins(ALL).%1$s(true);
                registry.addMapping("/templates").allowedOriginPatterns("*").%1$s(true);
                """.formatted(flag));
        assertThat(RuleTests.check(invalid, code)).hasSize(2)
                .allSatisfy(issue -> assertThat(issue.message()).contains(flag));
        assertThat(RuleTests.check(open, code)).hasSize(1);
    }

    @Test
    public void usesTheFinalStateOnTheSameReceiverAcrossAliases() {
        String code = settings("""
                CorsRegistration item = registry.addMapping("/x");
                item.allowedOrigins(ALL);
                CorsRegistration alias = item;
                alias.allowedOrigins("https://api.example").allowCredentials(true);
                CorsConfiguration policy = new CorsConfiguration();
                policy.applyPermitDefaultValues();
                policy.setAllowedOriginPatterns(List.of("https://*.example:[443,8443]"));
                policy.setAllowCredentials(Boolean.TRUE);
                registry.addMapping("/empty").allowedOrigins();
                """);
        assertThat(RuleTests.check(open, code)).isEmpty();
        assertThat(RuleTests.check(invalid, code)).isEmpty();
    }

    @Test
    public void readsArraysListsAndCommaSeparatedOrigins() {
        String code = settings("""
                CorsConfiguration policy = new CorsConfiguration();
                List<String> names = List.of("https://host.example", ALL);
                policy.setAllowedOrigins(names);
                policy.setAllowCredentials(Boolean.TRUE);
                policy.setAllowCredentials(false);
                registry.addMapping("/csv").allowedOrigins("https://host.example, *");
                registry.addMapping("/path").allowedOrigins(new String[]{ALL});
                """);
        assertThat(RuleTests.check(open, code)).hasSize(3)
                .allSatisfy(issue -> assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION));
        assertThat(RuleTests.check(invalid, code)).isEmpty();
    }

    @Test
    public void onlyAppliesImplicitOriginsWhenBothLevelsOmitThem() {
        String code = """
                @CrossOrigin(origins = "https://portal.example")
                @RestController class Service {
                    @GetMapping("/a") @CrossOrigin(allowedHeaders = "*")
                    public int first() { return 1; }
                    @GetMapping("/b") @CrossOrigin(exposedHeaders = {"*"}, allowCredentials = "true")
                    public int second() { return 2; }
                    @GetMapping("/c") @CrossOrigin(origins = "*")
                    public int third() { return 3; }
                }
                @CrossOrigin @RestController class Combined {
                    @CrossOrigin(originPatterns = "https://*.example")
                    @GetMapping public int fourth() { return 4; }
                }
                """;
        assertThat(RuleTests.lines(open, code)).containsExactly(7);
        assertThat(RuleTests.check(invalid, code)).isEmpty();
    }

    @Test
    public void appliesExplicitClassOriginsAndOverridesTheClassFlag() {
        String code = """
                @CrossOrigin(origins = "*", allowCredentials = "true")
                @RestController class Service {
                    @GetMapping("/closed") @CrossOrigin("https://portal.example")
                    public int inherited() { return 1; }
                    @GetMapping("/data") @CrossOrigin(allowCredentials = "false")
                    public int provided() { return 2; }
                }
                """;
        assertThat(RuleTests.lines(invalid, code)).containsExactly(1);
        assertThat(RuleTests.check(open, code)).extracting(Violation::confidence).containsExactly(Confidence.SUSPICION);
    }

    @Test
    public void doesNotCombineMutuallyExclusivePathsOrUnreachableChanges() {
        String code = settings("""
                CorsRegistration item = registry.addMapping("/card");
                if (restricted) {
                    item.allowedOrigins("https://app.example");
                } else {
                    item.allowedOrigins("*");
                }
                item.allowCredentials(restricted ? true : false);
                if (false) {
                    registry.addMapping("/other").allowedOrigins("*");
                }
                """);
        assertThat(RuleTests.check(invalid, code)).isEmpty();
        assertThat(RuleTests.check(open, code)).extracting(Violation::confidence).containsExactly(Confidence.SUSPICION);
    }

    @Test
    public void skipsOtherApisUnknownConfigurationAndInactiveClasses() {
        String code = """
                import demo.CrossOrigin;
                import demo.CorsRegistry;
                @CrossOrigin("*") class Test {
                    public void setup(CorsRegistry registry, Options options) {
                        registry.addMapping("/path").allowedOrigins("*");
                        options.setAllowedOrigins("*");
                    }
                }
                """;
        assertThat(RuleTests.check(open, code)).isEmpty();
        assertThat(RuleTests.check(open, settings("""
                registry.addMapping("/x").allowedHeaders("*").allowedOrigins(loadSites());
                registry.addMapping("/y").allowedOrigins("https://docs.example").allowedMethods("*");
                """))).isEmpty();
        assertThat(RuleTests.check(open, "@CrossOrigin(origins = \"${site}\") class Api {}")).isEmpty();
    }

    @Test
    public void resolvesModulePropertiesAndProfiles() {
        List<SourceFile> files = RuleTests.project(Map.of("Routes.java", """
                @CrossOrigin(origins = "${portal}", allowCredentials = "${cookies}") class Web {}
                @CrossOrigin(origins = "${site:https://example.org}") class Private {}
                @Profile("dev") @CrossOrigin class Local {}
                """));
        ConfigFile config = new ConfigFile(Path.of("application.properties"), List.of(
                new ConfigProperty("portal", "*", 1),
                new ConfigProperty("cookies", "true", 2),
                new ConfigProperty("spring.profiles.active", "prod", 3)));
        ScanContext context = new ScanContext(Path.of("."), files, List.of(config), List.of());
        SpringConditions.install(List.of(context));
        assertThat(invalid.checkContext(context)).extracting(Violation::line).containsExactly(1);
        assertThat(open.checkContext(context)).isEmpty();
    }
}
