package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;
import java.util.Map;

public final class SpringEventContracts {
    private SpringEventContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(1251, """
                        @Component class Receiver {
                            @EventListener public void created() { refresh(); }
                        }
                        """,
                        "@EventListener", "@EventListener(OrderCreated.class)"),
                change(1252, """
                        @Component class Taxes {
                            @EventListener public void changed(Tariff rate, Clock clock) { reload(rate); }
                        }
                        """,
                        "Tariff rate, Clock clock", "Tariff rate"),
                new RuleExample(1253,
                        Map.of("pom.xml", "<project><modelVersion>4.0.0</modelVersion><groupId>lab</groupId><artifactId>app</artifactId><version>1</version><dependencies><dependency><groupId>org.springframework</groupId><artifactId>spring-tx</artifactId><version>6.2.5</version></dependency></dependencies></project>", "src/main/java/Notifier.java", """
                        @Component class Notifier {
                            @TransactionalEventListener @Transactional
                            public void notify(Payment event) { track(event); }
                        }
                        """),
                        Map.of("pom.xml", "<project><modelVersion>4.0.0</modelVersion><groupId>lab</groupId><artifactId>app</artifactId><version>1</version><dependencies><dependency><groupId>org.springframework</groupId><artifactId>spring-tx</artifactId><version>6.2.5</version></dependency></dependencies></project>", "src/main/java/Notifier.java", """
                        @Component class Notifier {
                            @TransactionalEventListener @Transactional(propagation = Propagation.REQUIRES_NEW)
                            public void notify(Payment event) { track(event); }
                        }
                        """)),
                change(1254, """
                        @Component class ImportJobs {
                            @EventListener(defaultExecution = false) public void done(BatchDone event) { save(event); }
                        }
                        """,
                        "defaultExecution = false", "defaultExecution = true"),
                change(1255, """
                        @Component class Teams {
                            @EventListener public TeamSaved saved(TeamSaved event) { sync(event); return event; }
                        }
                        """,
                        "return event;", "return null;"),
                change(1256, """
                        @Component class Delivery {
                            @EventListener(value = Sent.class, classes = Failed.class)
                            public void update() { refresh(); }
                        }
                        """,
                        "value = Sent.class, classes = Failed.class", "classes = {Sent.class, Failed.class}"),
                change(1257, """
                        @Component class Orders {
                            @EventListener(condition = "#root.args[1].paid")
                            public void paid(Order event) { post(event); }
                        }
                        """,
                        "args[1]", "args[0]"),
                change(1258, """
                        @Component class Inbox {
                            @EventListener(Update.class) public void handle(Created event) { dispatch(event); }
                        }
                        class Update {}
                        class Created {}
                        """,
                        "handle(Created event)", "handle(Update event)"));
    }
}
