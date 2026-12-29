package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.resilience.annotation.EnableResilientMethods;
import org.springframework.scheduling.annotation.AsyncAnnotationBeanPostProcessor;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.RollbackOn;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAttribute;
import org.springframework.transaction.interceptor.TransactionAttributeSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.MissingEnableAnnotationRule;
import ru.akvine.zond.rules.logical.TransactionalRollbackForCheckedExceptionRule;
import ru.akvine.zond.rules.support.SpringConditions;

import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringConfigurationPrecisionTest {
    private static final String WORK = """
            @Service
            class Work {
                @Transactional
                public void write() throws IOException { throw new EOFException(); }
                @Async
                public void load() {}
            }
            """;

    @Import(Features.class)
    public static class App {
    }

    @Profile("batch")
    @EnableAsync
    @EnableResilientMethods
    @EnableTransactionManagement(rollbackOn = RollbackOn.ALL_EXCEPTIONS)
    public static class Features {
    }

    public static class Operations {
        @Transactional
        public void checked() {
        }

        @Transactional(noRollbackFor = EOFException.class)
        public void excluded() {
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"batch", "interactive"})
    public void actualSpringProcessorsAndDefaultPolicyDependOnImportedProfiles(String profile, @TempDir Path temp)
            throws ReflectiveOperationException {
        String config = """
                @Configuration @Import(Features.class) class App {}
                @Profile("batch") @EnableAsync @EnableResilientMethods
                @EnableTransactionManagement(rollbackOn = RollbackOn.ALL_EXCEPTIONS) class Features {}
                """;
        ScanContext context = new ProjectFixture(temp).source("Example.java", config + WORK)
                .write("application.properties", "spring.profiles.active=" + profile + "\n").context();
        SpringConditions.install(List.of(context));
        try (AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext()) {
            spring.getEnvironment().setActiveProfiles(profile);
            spring.register(App.class);
            spring.refresh();
            boolean enabled = !spring.getBeansOfType(AsyncAnnotationBeanPostProcessor.class).isEmpty();
            assertThat(new MissingEnableAnnotationRule().checkContext(context)).hasSize(enabled ? 0 : 1);
            TransactionAttributeSource source = spring.getBeanProvider(TransactionAttributeSource.class)
                    .getIfAvailable(org.springframework.transaction.annotation.AnnotationTransactionAttributeSource::new);
            boolean rollback = rollbackOnEof(source, "checked");
            assertThat(new TransactionalRollbackForCheckedExceptionRule().checkProject(context.sources()))
                    .hasSize(rollback ? 0 : 1);
            assertThat(rollbackOnEof(source, "excluded")).isFalse();
        }
    }

    @Test
    public void localExclusionOverridesGlobalDefaultAndDoesNotAssumeAnAccident() {
        String source = """
                @EnableTransactionManagement(rollbackOn = RollbackOn.ALL_EXCEPTIONS)
                @Configuration class Config {}
                class Work {
                    @Transactional(noRollbackFor = IOException.class)
                    public void allow() throws IOException { throw new EOFException(); }
                    @Transactional(rollbackFor = IllegalStateException.class)
                    public void covered() throws IOException { throw new EOFException(); }
                    @Transactional(noRollbackFor = IOException.class, rollbackFor = EOFException.class)
                    public void precise() throws IOException { throw new EOFException(); }
                }
                """;
        assertThat(RuleTests.check(new TransactionalRollbackForCheckedExceptionRule(), source))
                .singleElement().satisfies(item -> {
                    assertThat(item.line()).isEqualTo(4);
                    assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION);
                    assertThat(item.message()).contains("noRollbackFor", "EOFException");
                });
    }

    @Test
    public void unusedOrAmbiguousConfigurationDoesNotProveRollback() {
        for (String config : List.of(
                "@EnableTransactionManagement(rollbackOn=ALL_EXCEPTIONS) class Unused {}",
                "@Profile(\"external\") @EnableTransactionManagement(rollbackOn=ALL_EXCEPTIONS) @Configuration class Maybe {}",
                "@TestConfiguration @EnableTransactionManagement(rollbackOn=ALL_EXCEPTIONS) class Tests {}",
                "@Configuration @other.EnableTransactionManagement(rollbackOn=ALL_EXCEPTIONS) class Other {}",
                "@Configuration @EnableTransactionManagement(rollbackOn=ALL_EXCEPTIONS) class First {} "
                        + "@Configuration @EnableTransactionManagement class Second {}")) {
            assertThat(RuleTests.check(new TransactionalRollbackForCheckedExceptionRule(), config + "\n" + WORK))
                    .as(config).hasSize(1);
        }
    }

    @Test
    public void bothRulesFollowMetaAnnotationsAndCyclicImportsOnce() {
        Map<String, String> sources = Map.of(
                "App.java", "@Configuration @Import(First.class) class App {}",
                "First.java", "@Import(Second.class) class First {}",
                "Second.java", "@Import(First.class) @DataAccess class Second {}",
                "DataAccess.java", """
                        @EnableAsync @EnableTransactionManagement(rollbackOn = ALL_EXCEPTIONS)
                        @interface DataAccess {}
                        """,
                "Work.java", WORK);
        assertThat(RuleTests.checkProject(new TransactionalRollbackForCheckedExceptionRule(), sources)).isEmpty();
        assertThat(RuleTests.checkProject(new MissingEnableAnnotationRule(), sources)).isEmpty();
    }

    @Test
    public void projectWithSharedLibrariesKeepsApplicationSettingsSeparate(@TempDir Path temp) throws IOException {
        Path first = Files.createDirectories(temp.resolve("first"));
        Path second = Files.createDirectories(temp.resolve("second"));
        Files.writeString(first.resolve("build.gradle"), "");
        Files.writeString(second.resolve("build.gradle"), "");
        List<SourceFile> sources = RuleTests.project(Map.of(
                first.resolve("App.java").toString(), "package first; @SpringBootApplication @EnableAsync "
                        + "@EnableTransactionManagement(rollbackOn=ALL_EXCEPTIONS) class App {}\n" + WORK,
                second.resolve("App.java").toString(), "package second; @SpringBootApplication class App {}\n" + WORK));
        for (ProjectRule rule : List.of(new MissingEnableAnnotationRule(), new TransactionalRollbackForCheckedExceptionRule())) {
            assertThat(rule.checkProject(sources)).extracting(Violation::file)
                    .containsExactly(second.resolve("App.java"));
        }
    }

    @Test
    public void springRetryAndFrameworkRetryUseDifferentInfrastructure() {
        String source = """
                @Configuration @EnableRetry class Config {}
                @Service class Jobs {
                    @org.springframework.retry.annotation.Retryable public void old() {}
                    @org.springframework.resilience.annotation.Retryable public void modern() {}
                }
                """;
        MissingEnableAnnotationRule rule = new MissingEnableAnnotationRule();
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(item -> {
            assertThat(item.line()).isEqualTo(4);
            assertThat(item.message()).contains("EnableResilientMethods");
        });
        String modern = source.replace("@EnableRetry", "@EnableResilientMethods");
        assertThat(RuleTests.check(rule, modern)).singleElement().satisfies(item -> {
            assertThat(item.line()).isEqualTo(3);
            assertThat(item.message()).contains("EnableRetry");
        });
    }

    @Test
    public void classLevelAnnotationsRespectJpaAndForeignHomonyms() {
        String source = """
                @Configuration class Config {}
                @Entity @Cacheable class Row {}
                @foreign.Async class Foreign {}
                @Service @Async class Worker { public void run() {} }
                @Cacheable("items") @Service class Items { public String get() { return "item"; } }
                @Component class Disabled { @Scheduled(cron = "-") public void run() {} }
                """;
        assertThat(RuleTests.lines(new MissingEnableAnnotationRule(), source)).containsExactly(4, 5);
    }

    @Test
    public void aProcessorForRetriesDoesNotActivateConcurrencyLimits() {
        String source = """
                import org.springframework.resilience.annotation.*;
                @Configuration class Config {
                    @Bean public static RetryAnnotationBeanPostProcessor retries() {
                        return new RetryAnnotationBeanPostProcessor();
                    }
                }
                @Service class Work {
                    @Retryable public void save() {}
                    @ConcurrencyLimit(3) public void send() {}
                }
                """;
        assertThat(RuleTests.check(new MissingEnableAnnotationRule(), source)).singleElement().satisfies(item -> {
            assertThat(item.line()).isEqualTo(9);
            assertThat(item.message()).contains("ConcurrencyLimit", "EnableResilientMethods");
        });
    }

    public boolean rollbackOnEof(TransactionAttributeSource source, String method) throws ReflectiveOperationException {
        TransactionAttribute decision = source.getTransactionAttribute(Operations.class.getMethod(method), Operations.class);
        assertThat(decision).isNotNull();
        return decision.rollbackOn(new EOFException());
    }
}
