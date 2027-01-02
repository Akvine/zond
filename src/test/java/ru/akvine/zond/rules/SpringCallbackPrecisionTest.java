package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.CastWithoutInstanceofRule;
import ru.akvine.zond.rules.logical.ConstraintWithoutValidatedRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringCallbackPrecisionTest {
    private static final String REGISTER = """
            import org.springframework.core.ReactiveTypeDescriptor;
            import org.springframework.core.ReactiveAdapterRegistry;
            import reactor.core.publisher.Mono;
            public class Adapters {
                public void register(ReactiveAdapterRegistry registry) {
                    ReactiveTypeDescriptor desc = ReactiveTypeDescriptor.%s;
                    registry.registerReactiveType(desc, (Object o) -> (Mono<?>) o, Mono::from);
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"singleOptionalValue(Mono.class, Mono::empty)", "singleRequiredValue(Mono.class)",
            "multiValue(reactor.core.publisher.Mono.class, Mono::empty)"})
    public void conversionReceivesTheTypeDeclaredByItsOwnDescriptor(String expression) {
        CastWithoutInstanceofRule rule = new CastWithoutInstanceofRule();
        String source = REGISTER.formatted(expression);
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("Type(desc,", "TypeOverride(desc,"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("(Mono<?>) o", "(Flux<?>) o"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("(Mono<?>) o", "(other.Mono<?>) o"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("org.springframework.core.ReactiveAdapterRegistry",
                "custom.ReactiveAdapterRegistry"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("org.springframework.core.ReactiveTypeDescriptor",
                "custom.ReactiveTypeDescriptor"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("registry.register", "desc = next(); registry.register"))).hasSize(1);
    }

    @Test
    public void conversionDoesNotProveTheOtherParameterOrReverseDirection() {
        String source = REGISTER.formatted("singleRequiredValue(Mono.class)");
        CastWithoutInstanceofRule rule = new CastWithoutInstanceofRule();
        assertThat(RuleTests.lines(rule, source.replace("(Object o) -> (Mono<?>) o, Mono::from",
                "Mono::from, (Object o) -> (Mono<?>) o"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("registry) {", "registry, Object item) {")
                .replace("(Mono<?>) o", "(Mono<?>) item"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("(Mono<?>) o", "{ o = next(); return (Mono<?>) o; }")))
                .hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("singleRequiredValue", "customFactory"))).hasSize(1);
    }

    @Test
    public void registrySourceMayBeScannedAlongWithTheAdapters() {
        String source = """
                package org.springframework.core;
                import java.util.concurrent.Flow;
                public class ReactiveAdapterRegistry {
                    public static class Setup {
                        public void register(ReactiveAdapterRegistry registry) {
                            registry.registerReactiveType(
                                ReactiveTypeDescriptor.multiValue(Flow.Publisher.class, () -> empty()),
                                (Object input) -> convert((Flow.Publisher<?>) input), other());
                        }
                    }
                }
                """;
        String descriptor = "package org.springframework.core; public class ReactiveTypeDescriptor {}";
        CastWithoutInstanceofRule rule = new CastWithoutInstanceofRule();
        assertThat(RuleTests.checkProject(rule, java.util.Map.of(
                "ReactiveAdapterRegistry.java", source, "ReactiveTypeDescriptor.java", descriptor))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("org.springframework.core", "project"))).hasSize(1);
    }

    @Test
    public void onlyAMethodActuallySelectedAsAnMvcTestHandlerHasTheValidationContract() {
        String source = """
                import org.springframework.web.method.HandlerMethod;
                import org.springframework.web.testfixture.method.ResolvableMethod;
                import java.util.function.Consumer;
                class HandlerTests {
                    @Test public void inspect() {
                        HandlerMethod endpoint = handler(new Controller(), c -> c.save(person, errors));
                        adapter.handle(request, response, endpoint);
                    }
                    private static <T> HandlerMethod handler(T bean, Consumer<T> invocation) {
                        Method selected = ResolvableMethod.on((Class<T>) bean.getClass()).mockCall(invocation).method();
                        return new HandlerMethod(bean, selected).createWithValidateFlags();
                    }
                    @Component @RestController public static class Controller {
                        public String save(@Valid Person person, Errors errors) { return errors.toString(); }
                        public String save(Person person) { return ""; }
                    }
                }
                """;
        ConstraintWithoutValidatedRule rule = new ConstraintWithoutValidatedRule();
        Path test = Path.of("src/test/java/HandlerTests.java");
        assertThat(RuleTests.check(rule, test, source)).isEmpty();
        assertThat(RuleTests.check(rule, test, source.replace("save(person, errors)", "save(person)"))).hasSize(1);
        assertThat(RuleTests.check(rule, test, source.replace("new Controller()", "new Other()"))).hasSize(1);
        assertThat(RuleTests.check(rule, test, source.replace(".mockCall(invocation)", ".mockCall(other)"))).hasSize(1);
        assertThat(RuleTests.check(rule, test, source.replace("new HandlerMethod(bean, selected)", "another()"))).hasSize(1);
        assertThat(RuleTests.check(rule, test, source.replace("web.method.HandlerMethod", "other.HandlerMethod"))).hasSize(1);
        assertThat(RuleTests.check(rule, Path.of("src/main/java/Jobs.java"), source)).hasSize(1);
    }
}
