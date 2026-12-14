package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import accuracy.ScheduledFixture;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;

public class ApplicationEntryPrecisionTest {
    private static final String APP = "class App { public static void main(String[] args) {} }";

    public List<String> methods(List<SourceFile> files) {
        return new UnusedMethodRule().checkProject(files).stream().map(Violation::message).toList();
    }

    public List<String> classes(List<SourceFile> files) {
        return new UnusedClassRule().checkProject(files).stream().map(Violation::message).toList();
    }

    @Test
    public void comparesSpringRegistrationWithTheSameSourceInZond() throws IOException {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(ScheduledAnnotationBeanPostProcessor.class, ScheduledFixture.class);
            context.refresh();
            assertThat(context.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks()).hasSize(2);
        }
        String source = Files.readString(Path.of("src/test/java/accuracy/ScheduledFixture.java"));
        List<SourceFile> files = RuleTests.project(Map.of("App.java", APP, "ScheduledFixture.java", source));
        assertThat(classes(files)).isEmpty();
        assertThat(methods(files)).singleElement().asString().contains("ScheduledFixture.retired");
        for (SourceFile file : files) {
            assertThat(new UnusedCodeRule().check(file)).isEmpty();
        }
    }

    @Test
    public void usesNestedTypesViaQualifiedFieldsAndModuleServices() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "module-info.java", "module client { uses app.Channel; provides app.Channel with app.Provider; }",
                "App.java", """
                        package app;
                        class App { public static void main(String[] args) { int value = Settings.Live.FLAG; } }
                        class Settings {
                            static class Live { static int FLAG; }
                            static class Obsolete { static int FLAG; }
                        }
                        """,
                "Channel.java", "package app; public interface Channel {}",
                "Provider.java", "package app; public class Provider implements Channel {}"));
        assertThat(classes(files)).singleElement().asString().contains("'Obsolete'");
    }

    @Test
    public void callsThroughImplementationOnlyUseMatchingContract() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "App.java", """
                        class App {
                            public static void main(String[] args) { new Sender().send("ok"); }
                        }
                        """,
                "Sender.java", """
                        interface Port { void send(String text); void send(int count); }
                        abstract class Bridge implements Port {}
                        class Sender extends Bridge {
                            public void send(String text) {}
                            public void send(int count) {}
                        }
                        """));
        assertThat(new UnusedMethodRule().checkProject(files)).singleElement()
                .satisfies(violation -> assertThat(violation.message()).contains("Port.send", "send(int)"));
    }

    @Test
    public void bareAndComposedScheduledJobsLeadToLiveHelpersWithoutAnExplicitCaller() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "App.java", APP,
                "Jobs.java", """
                        @Scheduled(cron="0 0 1 * * *") @interface Nightly {}
                        @Nightly @interface CustomSchedule {}
                        class Maintenance {
                            @CustomSchedule public void rotate() { start(); }
                            public void start() { finish(); }
                            public void finish() { start(); }
                            public void obsolete() { other(); }
                            public void other() { obsolete(); }
                        }
                        class Cleanup {
                            @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 1000)
                            public void execute() { recycle(); }
                            public void recycle() {}
                        }
                        """));
        assertThat(classes(files)).isEmpty();
        assertThat(methods(files)).hasSize(2).allMatch(message ->
                message.contains("'Maintenance.obsolete'") || message.contains("'Maintenance.other'"));
    }

    @Test
    public void messagingEventsAndLifecycleAreIndependentRoots() {
        for (String annotation : List.of("JmsListener", "KafkaListener", "RabbitListener", "EventListener",
                "TransactionalEventListener", "PreDestroy", "PostConstruct", "Schedules", "PrePersist",
                "PostLoad", "SqsListener", "MessageMapping", "XxlJob")) {
            List<SourceFile> files = RuleTests.project(Map.of(
                    "App.java", APP,
                    "Worker.java", "class Worker { @" + annotation + " public void callback() { helper(); }"
                            + " public void helper() {} public void obsolete() {} }"));
            assertThat(classes(files)).as(annotation).isEmpty();
            assertThat(methods(files)).as(annotation).singleElement().asString().contains("Worker.obsolete");
        }
    }

    @Test
    public void configurationKeepsOnlyMethodsOfTheRegisteredBean(@TempDir Path root) throws IOException {
        Path sources = Files.createDirectories(root.resolve("src/main/java/demo"));
        Path resources = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(sources.resolve("App.java"), "package demo; " + APP);
        Files.writeString(sources.resolve("Worker.java"), """
                package demo;
                class Worker {
                    public void begin() { prepare(); }
                    public void prepare() {}
                    public void tick() { process(); }
                    public void process() {}
                    public void end() {}
                    public void retired() {}
                }
                """);
        Files.writeString(resources.resolve("jobs.xml"), """
                <beans xmlns:task="http://www.springframework.org/schema/task">
                    <task:scheduled-tasks>
                        <task:scheduled ref="night" method="tick" fixed-delay="1000"/>
                    </task:scheduled-tasks>
                    <bean id="night" class="demo.Worker" init-method="begin" destroy-method="end"/>
                </beans>
                """);
        List<SourceFile> files = new FileSystemSourceLoader().load(root, path -> true, List.of(), 2).sources();
        assertThat(classes(files)).isEmpty();
        assertThat(methods(files)).singleElement().asString().contains("Worker.retired");
    }

    @Test
    public void reflectionAndMethodReferencesSelectOwnerAndOverload() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "App.java", """
                        class App {
                            public static void main(String[] args) throws Exception {
                                One.class.getDeclaredMethod("dispatch", String.class);
                                One one = new One(); Runnable command = one::runJob;
                                Two unused = new Two();
                            }
                        }
                        """,
                "One.java", """
                        class One {
                            public void dispatch(String input) { validate(); }
                            public void validate() {}
                            public void dispatch(int input) {}
                            public void runJob() {}
                        }
                        """,
                "Two.java", "class Two { public void runJob() {} public void dispatch(String x) {} }"));
        assertThat(classes(files)).isEmpty();
        List<String> unused = methods(files);
        assertThat(unused).hasSize(3);
        assertThat(unused).anyMatch(text -> text.contains("Two.runJob"))
                .anyMatch(text -> text.contains("One.dispatch")).anyMatch(text -> text.contains("Two.dispatch"));
    }

    @Test
    public void unusedImportsAndMatchingLocalNamesAreNotTypeReferences() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "App.java", """
                        package demo;
                        import archive.Forgotten;
                        import live.Account;
                        class App {
                            public static void main(String[] args) {
                                Account account = new Account();
                                int Forgotten = 2;
                                System.out.println(Forgotten);
                            }
                        }
                        """,
                "archive/Forgotten.java", "package archive; public class Forgotten {}",
                "archive/Account.java", "package archive; public class Account {}",
                "live/Account.java", "package live; public class Account {}"));
        List<Violation> unused = new UnusedClassRule().checkProject(files);
        assertThat(unused).extracting(Violation::file)
                .containsExactlyInAnyOrder(Path.of("archive/Forgotten.java"), Path.of("archive/Account.java"));
    }
}
