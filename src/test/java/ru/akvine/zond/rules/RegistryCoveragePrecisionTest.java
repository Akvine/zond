package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.NullableDereferenceRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RegistryCoveragePrecisionTest {
    private static final String TYPES = """
            import java.util.*;
            enum Action { OPEN, CLOSE }
            interface Handler { Action key(); void run(); }
            abstract class Base implements Handler { public void run() {} }
            @Component @interface ActionHandler {}
            @ActionHandler class Open extends Base { public Action key() { return Action.OPEN; } }
            @Getter @RequiredArgsConstructor class Directory { private final Map<Action, Handler> handlers; }
            """;
    private static final String CONFIG = """
            import java.util.*;
            import static java.util.stream.Collectors.toMap;
            import static java.util.function.Function.identity;
            @Configuration class Config {
                @Bean Directory make(List<Handler> handlers) {
                    Map<Action, Handler> byKey = handlers.stream().collect(toMap(Handler::key, identity()));
                    return new Directory(byKey);
                }
            }
            """;
    private static final String SERVICE = """
            @Component @RequiredArgsConstructor class Service {
                private final Directory registry;
                void open() {
                    Action key = Action.OPEN;
                    Handler handler = registry.getHandlers().get(key);
                    handler.run();
                }
                void dispatch(Action key) {
                    Handler handler = registry.getHandlers().get(key);
                    handler.run();
                }
                void close() { dispatch(Action.CLOSE); }
            }
            """;

    @Test
    public void verifiesTheExactHandlerOnAConstantAndShowsTheUnregisteredCaller() {
        assertThat(RuleTests.checkProject(new NullableDereferenceRule(),
                Map.of("Types.java", TYPES, "Config.java", CONFIG, "Service.java", SERVICE)))
                .singleElement().satisfies(item -> {
                    assertThat(item.line()).isEqualTo(10);
                    assertThat(item.message()).contains("Action.CLOSE", "Service.close");
                });
        assertThat(RuleTests.checkProject(new NullableDereferenceRule(),
                Map.of("Types.java", TYPES, "Config.java", CONFIG,
                        "Service.java", SERVICE.replace("get(key)", "get(Action.OPEN)")))).isEmpty();
    }

    @Test
    public void keepsWarningsForProfilesConditionalSelectionAliasesAndMutation() {
        String project = CONFIG.replace("@Configuration", TYPES.substring(TYPES.indexOf("enum")) + "@Configuration") + SERVICE;
        for (String changed : new String[] {
                project.replace("@ActionHandler class", "@Profile(\"local\") @ActionHandler class"),
                project.replace("@Bean Directory", "@ConditionalOnProperty(\"flag\") @Bean Directory"),
                project.replace("List<Handler>", "@Qualifier(\"default\") List<Handler>"),
                project.replace("handlers.stream()", "handlers.stream().filter(this::enabled)"),
                project.replace("Action.OPEN;", "Action.CLOSE;").replace("key = Action.CLOSE;", "key = Action.OPEN;"),
                project.replace("void close() {", "void close() { registry.getHandlers().clear();"),
                project.replace("void close() {", "void close() { leak(registry.getHandlers());"),
                project.replace("void close() {", "void close() { new Directory(Map.of());")
        }) {
            assertThat(RuleTests.check(new NullableDereferenceRule(), changed)).as(changed)
                    .extracting(Violation::line).hasSize(2);
        }
    }
}
