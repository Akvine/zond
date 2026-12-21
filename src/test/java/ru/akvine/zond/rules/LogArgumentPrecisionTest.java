package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.LogPlaceholderMismatchRule;
import ru.akvine.zond.rules.security.LogInjectionRule;

import static org.assertj.core.api.Assertions.assertThat;

public class LogArgumentPrecisionTest {
    @Test
    public void valuesWithoutASlf4jSlotAreStillReportedByTheFormattingRule() {
        String source = """
                @Slf4j class Search {
                    @GetMapping void find(@RequestParam String name) {
                        logger.info("search", name);
                        logger.info("found {}", name);
                        logger.info("ignored \\\\{}", name);
                        logger.info("two {} {}", "a", name);
                        logger.info("only {}", "a", name);
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactly(4, 6);
        assertThat(RuleTests.lines(new LogPlaceholderMismatchRule(), source)).containsExactly(3, 5, 7);
    }

    @Test
    public void enumWithCustomRenderingAndAdditionalTextRemainVisible() {
        String source = """
                enum State { OK, DONE }
                enum Other { UNSURE; public String toString() { return label(); } }
                enum More { ONE { public String toString() { return display(); } } }
                @Slf4j class Handlers {
                    @PostMapping void apply(@RequestBody Query query, @RequestParam String note) {
                        State state = query.getState();
                        Other other = query.getOther();
                        More more = query.getMore();
                        log.info("{}", state);
                        log.info("{}", other);
                        log.info("{}", more);
                        log.info("{} {}", state, note);
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactly(10, 11, 12);
    }

    @Test
    public void queueMetadataAndPayloadAreDifferentSources() {
        String source = """
                import org.springframework.amqp.core.Message;
                @Slf4j class Consumer {
                    @RabbitListener void process(@Payload String text, Message input) {
                        String queue = input.getMessageProperties().getConsumerQueue();
                        log.info("{}", queue);
                        log.info("{} {}", queue, text);
                    }
                    @RabbitListener void replace(@Payload String text, Message input) {
                        input.getMessageProperties().setConsumerQueue(text);
                        log.info("{}", input.getMessageProperties().getConsumerQueue());
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactly(6, 10);
    }

    @Test
    public void aFailedConversionOrReassignmentDoesNotValidateTheLoggedValue() {
        String source = """
                @Slf4j class Amounts {
                    @GetMapping void read(@RequestParam String text, @RequestParam String other) {
                        int number;
                        try {
                            number = Integer.parseInt(text);
                        } catch (NumberFormatException error) {
                            log.info("{}", text);
                            throw error;
                        }
                        if (number < 0) { log.info("{}", text); }
                        text = other;
                        log.info("{}", text);
                    }
                    @GetMapping void optional(@RequestParam String text) {
                        try { Long.parseLong(text); } catch (NumberFormatException ignored) {}
                        log.info("{}", text);
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactly(7, 12, 16);
    }

    @Test
    public void successfulEnumLookupOnlyProtectsTheSameStableField() {
        String source = """
                enum State { READY, FAILED }
                class Query {
                    private String state;
                    public String getState() { return state; }
                }
                @Slf4j class Jobs {
                    @PostMapping void list(@RequestBody Query query, @RequestParam String text) {
                        if (State.valueOf(query.getState()) == State.READY) {
                            log.info("{}", query.getState());
                            log.info("{}", text);
                        }
                        if (State.valueOf(query.getState()) == State.FAILED) {
                            query.setState(text);
                            log.info("{}", query.getState());
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactly(10, 14);
    }
}
