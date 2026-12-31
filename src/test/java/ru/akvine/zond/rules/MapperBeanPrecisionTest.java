package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;
import ru.akvine.zond.rules.performance.MapperPerCallRule;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class MapperBeanPrecisionTest {
    @Configuration
    public static class Config {
        @Bean
        @Scope("prototype")
        public JsonMapper mapper() {
            return JsonMapper.builder().build();
        }
    }

    public static class Consumer {
        public final JsonMapper mapper;

        public Consumer(JsonMapper mapper) {
            this.mapper = mapper;
        }
    }

    private static final String PROGRAM = """
            import org.springframework.context.annotation.*;
            import org.springframework.beans.factory.ObjectProvider;
            import tools.jackson.databind.json.JsonMapper;
            public class App {
                @Configuration
                public static class Config {
                    @Bean
                    @Scope("prototype")
                    public JsonMapper mapper() {
                        return JsonMapper.builder().build();
                    }
                }
                public static class Consumer {
                    public final JsonMapper mapper;
                    public Consumer(JsonMapper mapper) { this.mapper = mapper; }
                }
                public static void run() {
                    try (AnnotationConfigApplicationContext ctx =
                            new AnnotationConfigApplicationContext(Config.class, Consumer.class)) {
                        %s
                    }
                }
            }
            """;

    public static List<Integer> lines(String source) {
        return RuleTests.lines(new MapperPerCallRule(), source);
    }

    public static String loop(String code) {
        return PROGRAM.formatted("for (int i = 0; i < 80; i++) { " + code + " }");
    }

    @Test
    public void verifiesThePrototypeLifetimeAgainstSpring() {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(Config.class, Consumer.class)) {
            JsonMapper first = context.getBean(Consumer.class).mapper;
            assertThat(context.getBean(Consumer.class).mapper).isSameAs(first);
            assertThat(context.getBean(JsonMapper.class)).isNotSameAs(context.getBean(JsonMapper.class));
            assertThat(context.getBeanProvider(JsonMapper.class).getObject()).isNotSameAs(first);
        }
        String consumer = loop("JsonMapper mapper = ctx.getBean(Consumer.class).mapper;");
        assertThat(lines(consumer)).isEmpty();
        assertThat(lines(consumer.replace("public static class Consumer", "@Scope(\"prototype\") public static class Consumer")))
                .containsExactly(10);
        assertThat(lines(PROGRAM.formatted("""
                JsonMapper mapper = ctx.getBean(JsonMapper.class);
                for (int i = 0; i < 80; i++) { mapper.reader(); }
                """))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ctx.getBean(JsonMapper.class);", "ctx.getBean(\"mapper\");",
            "ctx.getBean(\"mapper\", JsonMapper.class);", "ctx.getBeanProvider(JsonMapper.class).getObject();",
            "ctx.getBean(Config.class).mapper();"})
    public void verifiesTheScopeAndTheActualLookup(String code) {
        String source = loop(code);
        assertThat(lines(source)).containsExactly(10);
        assertThat(lines(source.replace("prototype", "singleton"))).isEmpty();
        assertThat(lines(source.replace("@Scope(\"prototype\")", ""))).isEmpty();
    }

    @Test
    public void checksNameProviderAndConfigurationProxy() {
        assertThat(lines(loop("ctx.getBean(\"another\");"))).isEmpty();
        assertThat(lines(loop("ctx.getBean(String.class);"))).isEmpty();
        assertThat(lines(PROGRAM.formatted("""
                ObjectProvider<JsonMapper> provider = ctx.getBeanProvider(JsonMapper.class);
                for (int i = 0; i < 32; i++) { provider.getObject(); }
                """))).containsExactly(10);
        String explicit = loop("ctx.getBean(Config.class).mapper();").replace("prototype", "singleton");
        assertThat(lines(explicit)).isEmpty();
        assertThat(lines(explicit.replace("@Configuration", "@Configuration(proxyBeanMethods = false)")))
                .containsExactly(10);
    }

    @Test
    public void keepsRequestAndApplicationScopesSeparate() {
        String source = PROGRAM.formatted("ctx.getBean(Consumer.class);");
        assertThat(lines(source.replace("@Scope(\"prototype\")", "@RequestScope"))).containsExactly(10);
        assertThat(lines(source.replace("@Scope(\"prototype\")", "@Scope(\"application\")"))).isEmpty();
        assertThat(lines(source.replace("@Scope(\"prototype\")", "@Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)")))
                .isEmpty();
    }
}
