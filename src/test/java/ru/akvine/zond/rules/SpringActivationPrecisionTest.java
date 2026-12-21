package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.logical.MissingEnableAnnotationRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringActivationPrecisionTest {
    private static final String APP = "@SpringBootApplication class App {}";
    private static final String JOBS = "@Service class Jobs { @Async public void load() {} }";

    @Test
    public void aTestOnlyConfigurationDoesNotActivateAnApplicationBean() {
        assertThat(RuleTests.checkProject(new MissingEnableAnnotationRule(), Map.of(
                "src/main/java/App.java", APP,
                "src/main/java/Jobs.java", JOBS,
                "src/test/java/TestConfig.java", "@EnableAsync @Configuration class TestConfig {}")))
                .singleElement().satisfies(item -> {
                    assertThat(item.message()).contains("@EnableAsync", "импортированные модули");
                    assertThat(item.confidence()).isEqualTo(Confidence.PROBABLE);
                });
    }

    @Test
    public void aComposedAnnotationHasToBeAppliedToConfiguration() {
        String composite = "@EnableAsync @interface CustomAsync {}";
        assertThat(RuleTests.checkProject(new MissingEnableAnnotationRule(), Map.of(
                "App.java", APP, "Jobs.java", JOBS, "CustomAsync.java", composite))).hasSize(1);
        assertThat(RuleTests.checkProject(new MissingEnableAnnotationRule(), Map.of(
                "App.java", "@CustomAsync " + APP, "Jobs.java", JOBS, "CustomAsync.java", composite))).isEmpty();
    }

    @Test
    public void detectsAnExplicitProcessorAndIgnoresUnrelatedMethodAnnotations() {
        String explicit = """
                import org.springframework.scheduling.annotation.AsyncAnnotationBeanPostProcessor;
                @Configuration class Config {
                    @Bean AsyncAnnotationBeanPostProcessor async() { return new AsyncAnnotationBeanPostProcessor(); }
                }
                """;
        assertThat(RuleTests.checkProject(new MissingEnableAnnotationRule(),
                Map.of("Config.java", explicit, "Jobs.java", JOBS))).isEmpty();
        assertThat(RuleTests.checkProject(new MissingEnableAnnotationRule(),
                Map.of("App.java", APP, "Jobs.java", "import example.Async; " + JOBS))).isEmpty();
        assertThat(RuleTests.checkProject(new MissingEnableAnnotationRule(),
                Map.of("App.java", APP, "Jobs.java", JOBS, "Async.java", "@interface Async {}"))).isEmpty();
    }
}
