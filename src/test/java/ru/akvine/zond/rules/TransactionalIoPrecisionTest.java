package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.resources.TransactionalFileIoRule;
import ru.akvine.zond.rules.resources.TransactionalHttpCallRule;

import static org.assertj.core.api.Assertions.assertThat;

public class TransactionalIoPrecisionTest {
    private static final String RECEIVERS = """
            import java.nio.file.*;
            import java.util.*;
            interface Handler {
                public void publish(String id) throws Exception;
                public static Handler cached() { return new Local(); }
            }
            class Local implements Handler {
                public void publish(String id) { System.out.println(id); }
            }
            class Remote implements Handler {
                RestTemplate client;
                public void publish(String id) throws Exception {
                    Files.readString(Path.of(id));
                    client.getForObject("/items/" + id, String.class);
                }
            }
            class Service {
                public void notify(String id, Handler handler) throws Exception {
                    Handler actual = handler;
                    actual.publish(id);
                }
                public void run(String id) throws Exception {
                    notify(id, Handler.cached());
                    %s
                }
                @Transactional public void save(String id) throws Exception {
                    run(id);
                }
                public void refresh(List<String> ids) throws Exception {
                    for (String id : ids) { run(id); }
                }
            }
            """;

    public void verify(String extra, int count) {
        String source = RECEIVERS.formatted(extra);
        for (Rule rule : new Rule[]{new TransactionalHttpCallRule(), new TransactionalFileIoRule(),
                new HttpCallInLoopRule()}) {
            assertThat(RuleTests.lines(rule, source)).as(rule.code()).hasSize(count);
        }
    }

    @Test
    public void followsTheActualReceiverInsideTransactions() {
        verify("", 0);
        verify("notify(id, new Local());", 0);
    }

    @Test
    public void reopensAnAlternativePathAfterRejectingADifferentReceiver() {
        verify("notify(id, new Remote());", 1);
    }

    @Test
    public void callerSelectsTheExecutedBranchAndTheTransport() {
        String code = """
                import java.net.*;
                class Service {
                    public void fetch(boolean enabled, URL location) throws Exception {
                        if (enabled) { location.openStream().close(); }
                    }
                    @Transactional public void store(String id) throws Exception {
                        URL local = URI.create("file:/tmp/" + id).toURL();
                        URL remote = URI.create("https://example.invalid/" + id).toURL();
                        fetch(true, local);
                        fetch(false, remote);
                        fetch(true, remote);
                    }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalHttpCallRule(), code)).containsExactly(11);
    }

    @ParameterizedTest
    @ValueSource(strings = {"URL target = remote; target.openConnection().setReadTimeout(100);",
            "URLConnection option = remote.openConnection(); option.setDoOutput(true);",
            "URLConnection option = open(remote); option.setDoOutput(true);",
            "open(remote);"})
    public void preparingAConnectionDoesNotBlockTheTransaction(String action) {
        String code = """
                import java.net.*;
                class Service {
                    public URLConnection open(URL url) throws Exception { return url.openConnection(); }
                    @Transactional public void store(URL remote) throws Exception {
                        %s
                        URLConnection connection = open(remote);
                        connection.connect();
                    }
                }
                """.formatted(action);
        assertThat(RuleTests.lines(new TransactionalHttpCallRule(), code)).containsExactly(6);
    }

    @Test
    public void doesNotChargeUnsubscribedPublishersToTheTransaction() {
        String code = """
                class Service {
                    WebClient webClient;
                    @Transactional public void store() {
                        webClient.get().uri("/preview").retrieve().bodyToMono(String.class);
                        webClient.get().uri("/write").retrieve().bodyToMono(String.class).block();
                    }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalHttpCallRule(), code)).containsExactly(5);
    }

    @Test
    public void capturesFactoryArgumentsWhenCallingReturnedTasks() {
        String code = """
                import java.util.concurrent.Callable;
                import java.net.*;
                class Service {
                    public Callable<String> fetch(URL url) {
                        return () -> { url.openStream().close(); return "done"; };
                    }
                    @Transactional public void store(URL remote) throws Exception {
                        Callable<String> local = fetch(URI.create("file:/tmp/queue").toURL());
                        local.call();
                        fetch(remote).call();
                    }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalHttpCallRule(), code)).containsExactly(10);
    }
}
