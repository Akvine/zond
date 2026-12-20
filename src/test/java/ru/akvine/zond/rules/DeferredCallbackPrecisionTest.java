package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.resources.TransactionalHttpCallRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class DeferredCallbackPrecisionTest {
    @Test
    public void creatingAConsumerDoesNotRunSqlAndInvocationCarriesTheDiagnostic() {
        String body = """
                class Scripts {
                    JdbcTemplate jdbc;
                    private Consumer<String> callback() {
                        return sql -> { jdbc.execute(sql); };
                    }
                    public void build(List<String> batch) {
                        for (String line : batch) {
                            Consumer<String> unused = callback();
                            Consumer<String> command = callback();
                            command.accept(line);
                        }
                    }
                }
                """;
        List<Violation> violations = RuleTests.checkProject(new RepositoryCallInLoopRule(), Map.of("Scripts.java", body));
        assertThat(violations).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(10);
            assertThat(issue.message()).contains("accept", "callback", "jdbc.execute");
        });
    }

    @Test
    public void aReturnedSupplierDoesNotRunWhileTheFactoryTransactionIsActive() {
        String body = """
                class Partner {
                    RestTemplate rest;
                    @Transactional public Supplier<String> create() {
                        return () -> rest.getForObject("https://example.invalid", String.class);
                    }
                    @Transactional public void run() {
                        Supplier<String> supplier = create();
                        supplier.get();
                    }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalHttpCallRule(), body)).containsExactly(8);
    }

    @Test
    public void callbackBodyAndFactoryBodyAreCheckedInDifferentScopes() {
        String body = """
                class Partner {
                    RestTemplate rest;
                    public Runnable prepare() {
                        rest.getForObject("https://first.invalid", String.class);
                        return () -> send();
                    }
                    private void send() { rest.getForObject("https://second.invalid", String.class); }
                    @Transactional public void run() {
                        Runnable action = prepare();
                        action.run();
                    }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalHttpCallRule(), body)).containsExactlyInAnyOrder(9, 10);
    }

    @Test
    public void streamMappingAndExecutingTheReturnedFunctionBothRetainCoverage() {
        String body = """
                class Partner {
                    JdbcTemplate jdbc;
                    public Function<Integer, Integer> make() {
                        return value -> { return jdbc.queryForObject("select total from t where id = ?", Integer.class, value); };
                    }
                    public void run(List<Integer> ids) {
                        ids.stream().map(id -> make().apply(id)).toList();
                        ids.stream().map(id -> jdbc.queryForObject("select total from t where id = ?", Integer.class, id)).toList();
                    }
                }
                """;
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), body)).containsExactlyInAnyOrder(7, 8);
    }
}
