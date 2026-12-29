package ru.akvine.zond.rules;

import accuracy.AdviceFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;
import ru.akvine.zond.rules.support.ApplicationEntrypoints;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MethodAdvicePrecisionTest {
    private static final String APP = "class App { public static void main(String[] args) {} }";

    public List<SourceFile> sources(String source) {
        List<SourceFile> files = RuleTests.project(Map.of("App.java", APP, "Worker.java", source));
        ApplicationEntrypoints.install(files);
        return files;
    }

    @Test
    public void actualSpringInvocationsAndScheduledTaskRemainLive() throws IOException {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(ScheduledAnnotationBeanPostProcessor.class, AdviceFixture.class);
            context.refresh();
            AdviceFixture bean = context.getBean(AdviceFixture.class);
            assertThat(bean.injected).isTrue();
            assertThat(bean.observed).isTrue();
            assertThat(bean.dormant).isFalse();
            assertThat(context.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks()).hasSize(1);
        }
        List<SourceFile> files = sources(Files.readString(Path.of("src/test/java/accuracy/AdviceFixture.java")));
        assertThat(new UnusedClassRule().checkProject(files)).isEmpty();
        assertThat(new UnusedMethodRule().checkProject(files)).extracting(Violation::message)
                .singleElement().asString().contains("AdviceFixture.retired");
        assertThat(files.stream().flatMap(file -> new UnusedCodeRule().check(file).stream()))
                .extracting(Violation::message).singleElement().asString().contains("legacy");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "org.springframework.transaction.annotation.Transactional",
            "org.springframework.scheduling.annotation.Async",
            "org.springframework.cache.annotation.CacheEvict",
            "org.springframework.cache.annotation.Cacheable",
            "org.springframework.cache.annotation.CachePut",
            "org.springframework.resilience.annotation.Retryable",
            "org.springframework.retry.annotation.Retryable",
            "org.springframework.resilience.annotation.ConcurrencyLimit(2)",
            "org.springframework.security.access.prepost.PreAuthorize(\"isAuthenticated()\")",
            "org.springframework.validation.annotation.Validated",
            "jakarta.transaction.Transactional"
    })
    public void interceptorAloneDoesNotSupplyACaller(String annotation) {
        List<SourceFile> files = sources("""
                @Service class Worker {
                    @%1$s public void retired() {}
                    @%1$s public void current() {}
                    @%1$s private void helper() {}
                    @%1$s @Scheduled(fixedDelay = 1000) public void update() { current(); helper(); }
                }
                """.formatted(annotation));
        assertThat(new UnusedMethodRule().checkProject(files)).extracting(Violation::line).containsExactly(2);
        assertThat(files.stream().flatMap(file -> new UnusedCodeRule().check(file).stream())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "import app.jobs.Async;",
            "@Scheduled(fixedDelay = 1000) @interface Async {}",
            "import org.springframework.scheduling.annotation.*; @interface Async {}",
            ""
    })
    public void doesNotAssumeUnknownAnnotationsAreSpringAdvice(String declaration) {
        List<SourceFile> files = sources(declaration + """
                 @Service class Worker {
                    @Async public void execute() {}
                    @Async private void reserve() {}
                    @Scheduled(fixedDelay=1000) public void tick() {}
                }
                """);
        assertThat(new UnusedMethodRule().checkProject(files)).isEmpty();
        assertThat(files.stream().flatMap(file -> new UnusedCodeRule().check(file).stream())).isEmpty();
    }

    @Test
    public void dependencyInjectionMethodIsActiveEvenWithoutCallersOfTheBean() {
        List<SourceFile> files = sources("""
                @Service class Worker {
                    @Autowired public void wire(Registry registry) { registry.register(this); }
                    public void execute() {}
                }
                """);
        assertThat(new UnusedClassRule().checkProject(files)).isEmpty();
    }
}
