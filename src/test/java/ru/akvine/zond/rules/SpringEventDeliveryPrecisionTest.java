package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ConflictingEventListenerAliasesRule;
import ru.akvine.zond.rules.logical.IncompatibleEventTransactionRule;
import ru.akvine.zond.rules.logical.IncompatibleSpringEventTypeRule;
import ru.akvine.zond.rules.logical.MissingSpringEventTypeRule;
import ru.akvine.zond.rules.logical.RepublishedSpringEventRule;
import ru.akvine.zond.rules.logical.SpringEventArgumentIndexRule;
import ru.akvine.zond.rules.logical.TransactionalEventOutsideTransactionRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringEventDeliveryPrecisionTest {
    private static final String PUBLISH = "publisher.publishEvent(new Paid());";
    private static final String ORDERS = """
            class Orders {
                ApplicationEventPublisher publisher;
                TransactionTemplate scope;
                %s
            }
            class Billing {
                @TransactionalEventListener public void paid(Paid event) {}
            }
            class Paid {}
            """;
    private static final String VERSION = """
            <project><modelVersion>4.0.0</modelVersion><groupId>app</groupId>
            <artifactId>orders</artifactId><version>1</version>
            <dependencies><dependency><groupId>org.springframework</groupId>
            <artifactId>spring-tx</artifactId><version>%s</version></dependency></dependencies></project>
            """;

    @TempDir
    public Path folder;

    @Test
    public void checksVersionOnTheActualBuild() {
        String classLevel = """
                @Transactional class Listener {
                    @TransactionalEventListener public void read(Paid event) {}
                }
                """;
        String before = classLevel.replace("@TransactionalEventListener",
                "@TransactionalEventListener(phase=TransactionPhase.BEFORE_COMMIT)");
        assertThat(transaction("6.1.13", classLevel)).isEmpty();
        assertThat(transaction("6.2.0", classLevel)).hasSize(1);
        assertThat(transaction("6.2.9", before)).hasSize(1);
        assertThat(transaction("6.2.10", before)).isEmpty();
        assertThat(transaction("7.0.9", before)).isEmpty();
        assertThat(transaction("7.0.9", classLevel)).hasSize(1);
        assertThat(transaction("7.0.9", classLevel.replace("public void",
                "@Transactional(propagation=Propagation.NOT_SUPPORTED) public void"))).isEmpty();
        String method = classLevel.replace("@Transactional class", "class")
                .replace("public void", "@Transactional public void");
        assertThat(transaction("5.3.20", method)).isEmpty();
        assertThat(transaction("6.1.6", method)).hasSize(1);
    }

    @Test
    public void conditionAndAliasesBelongToSpring() {
        String method = "class Handler { @EventListener%s public void receive(Order event) {} }";
        assertThat(RuleTests.check(new SpringEventArgumentIndexRule(),
                method.formatted("(condition = \"#root.args[1] != null\")"))).hasSize(1);
        assertThat(RuleTests.check(new SpringEventArgumentIndexRule(),
                method.formatted("(condition = \"#root.args[0] != null\")"))).isEmpty();
        assertThat(RuleTests.check(new ConflictingEventListenerAliasesRule(),
                method.formatted("(classes=Order.class, value=Order.class)"))).isEmpty();
        assertThat(RuleTests.check(new ConflictingEventListenerAliasesRule(),
                method.formatted("(classes=Order.class, value=Customer.class)"))).hasSize(1);
        assertThat(RuleTests.check(new MissingSpringEventTypeRule(),
                "import demo.EventListener; class Widget { @EventListener public void open() {} }")).isEmpty();
    }

    @Test
    public void respectsSubtypesAndChecksTheSecondEventToo() {
        String source = """
                class Event {}
                class Paid extends Event {}
                class Rejected extends Event {}
                class Receiver {
                    @EventListener({Paid.class, Rejected.class})
                    public void receive(Event item) {}
                }
                """;
        assertThat(RuleTests.check(new IncompatibleSpringEventTypeRule(), source)).isEmpty();
        assertThat(RuleTests.check(new IncompatibleSpringEventTypeRule(),
                source.replace("Event item", "Paid item"))).hasSize(1);
    }

    @Test
    public void returningTheSameEventPublishesItAgain() {
        String source = "class Listen { @EventListener public Event process(Event input) { return input; } }";
        assertThat(RuleTests.check(new RepublishedSpringEventRule(), source)).hasSize(1);
        assertThat(RuleTests.check(new RepublishedSpringEventRule(),
                source.replace("return input;", "if (input.done()) { return null; } return input;"))).isEmpty();
        assertThat(RuleTests.check(new RepublishedSpringEventRule(),
                source.replace("@EventListener", "@Async @EventListener"))).isEmpty();
    }

    @Test
    public void followsEveryCallPathAndDetectsSelfInvocation() {
        assertThat(published("public void start() { call(); } @Transactional public void call() { "
                + PUBLISH + " }")).hasSize(1);
        assertThat(published("@Transactional public void start() { call(); } private void call() { "
                + PUBLISH + " }")).isEmpty();
        assertThat(published("@Transactional public void start() { call(); } public void other() { call(); }"
                + " private void call() { " + PUBLISH + " }")).hasSize(1);
        assertThat(published("@Transactional(propagation=SUPPORTS) public void start() { "
                + PUBLISH + " }")).hasSize(1);
    }

    @Test
    public void templateAndTaskOrderMatters() {
        String submit = "@Transactional public void start() { CompletableFuture.runAsync(() -> { %s }); }";
        assertThat(published(submit.formatted(PUBLISH))).hasSize(1);
        assertThat(published(submit.formatted("scope.executeWithoutResult(tx -> { " + PUBLISH + " });"))).isEmpty();
        assertThat(published("public void start() { scope.executeWithoutResult(tx -> { " + PUBLISH + " }); }")).isEmpty();
    }

    @Test
    public void handlesExplicitTypesConstantsAndUnrelatedPublishers() {
        String source = ORDERS.formatted("public void start() { " + PUBLISH + " }")
                .replace("@TransactionalEventListener", "@TransactionalEventListener(classes=Paid.class)")
                .replace("void paid(Paid", "void paid(Object");
        TransactionalEventOutsideTransactionRule rule = new TransactionalEventOutsideTransactionRule();
        assertThat(RuleTests.check(rule, source)).hasSize(1);
        assertThat(RuleTests.check(rule, source.replace("classes=Paid.class", "classes=Cancelled.class"))).isEmpty();
        assertThat(RuleTests.check(rule, source.replace("classes=Paid.class", "classes=Paid.class, fallbackExecution=ALLOW")
                .replace("class Billing {", "class Billing { static final boolean ALLOW=true;"))).isEmpty();
        assertThat(RuleTests.check(rule, source.replace("ApplicationEventPublisher", "LocalBus")
                + " class LocalBus { public void publishEvent(Paid event) {} }")).isEmpty();
    }

    @Test
    public void differentPackagesDoNotShareAnEventType() {
        Map<String, String> files = Map.of("a/Paid.java", "package a; public class Paid {}",
                "b/Paid.java", "package b; public class Paid {}",
                "a/Send.java", "package a; class Send { ApplicationEventPublisher publisher;"
                        + " public void start(){ publisher.publishEvent(new Paid()); } }",
                "b/Get.java", "package b; class Get { @TransactionalEventListener public void run(Paid paid) {} }");
        assertThat(RuleTests.checkProject(new TransactionalEventOutsideTransactionRule(), files)).isEmpty();
    }

    private List<Violation> transaction(String version, String source) {
        return new ProjectFixture(folder).write("pom.xml", VERSION.formatted(version))
                .source("Listener.java", source).check(new IncompatibleEventTransactionRule());
    }

    private List<Violation> published(String members) {
        return RuleTests.check(new TransactionalEventOutsideTransactionRule(), ORDERS.formatted(members));
    }
}
