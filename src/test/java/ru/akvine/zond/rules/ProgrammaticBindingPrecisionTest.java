package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedConfigPropertyRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ProgrammaticBindingPrecisionTest {
    public record Options(int maxAttempts, Retry retry) {
    }

    public record Retry(int limit) {
    }

    public record Input(String path, String expression, Bindable<?> type) {
    }

    public static Stream<Input> inputs() {
        return Stream.of(
                new Input("", "Bindable.of(Integer.class)", Bindable.of(Integer.class)),
                new Input(".max-attempts", "Bindable.of(Options.class)", Bindable.of(Options.class)),
                new Input(".retry.limit", "Bindable.of(Options.class)", Bindable.of(Options.class)),
                new Input("[0].retry.limit", "Bindable.listOf(Options.class)", Bindable.listOf(Options.class)),
                new Input("[0].max-attempts", "Bindable.setOf(Options.class)", Bindable.setOf(Options.class)),
                new Input("[0]", "Bindable.listOf(Integer.class)", Bindable.listOf(Integer.class)),
                new Input("", "Bindable.setOf(Integer.class)", Bindable.setOf(Integer.class)),
                new Input(".blue", "Bindable.mapOf(String.class, Integer.class)", Bindable.mapOf(String.class, Integer.class)),
                new Input("[eu.west].retry.limit", "Bindable.mapOf(String.class, Options.class)",
                        Bindable.mapOf(String.class, Options.class)));
    }

    public Binder binder(String name, String value) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("application", Map.of(name, value)));
        return Binder.get(env);
    }

    public List<Violation> check(String statement, ConfigProperty... properties) {
        SourceFile code = RuleTests.parse(Path.of("Settings.java"), """
                import java.util.Map;
                import org.springframework.core.env.Environment;
                import org.springframework.boot.context.properties.bind.*;
                import org.springframework.boot.context.properties.source.*;
                class Settings {
                    record Options(int maxAttempts, Retry retry) {}
                    record Retry(int limit) {}
                    void read(Environment environment) {
                        %s
                    }
                }
                """.formatted(statement));
        ConfigFile file = new ConfigFile(Path.of("application.properties"), List.of(properties));
        return new UnusedConfigPropertyRule().checkContext(
                new ScanContext(Path.of("."), List.of(code), List.of(file), List.of()));
    }

    @ParameterizedTest
    @MethodSource("inputs")
    public void verifiesConversionAtTheSelectedElement(Input sample) {
        String key = "shop.client" + sample.path();
        String invalid = "999999999999";
        assertThat(binder(key, "12").bind("shop.client", sample.type()).isBound()).isTrue();
        assertThatThrownBy(() -> binder(key, invalid).bind("shop.client", sample.type())).isInstanceOf(BindException.class);
        for (String statement : List.of(
                "Binder.get(environment).bind(\"shop.client\", %s);",
                """
                Binder source = new Binder(ConfigurationPropertySources.get(environment));
                String prefix = "shop.client";
                Bindable<?> target = %s;
                source.bindOrCreate(prefix, target);
                """,
                "Binder.get(environment).bind(ConfigurationPropertyName.of(\"shop.client\"), %s, BindHandler.DEFAULT);")) {
            String program = statement.formatted(sample.expression());
            assertThat(check(program, new ConfigProperty(key, "12", 1))).isEmpty();
            assertThat(check(program, new ConfigProperty(key, invalid, 1))).singleElement().satisfies(issue -> {
                assertThat(issue.message()).contains("Binder", "преобразовать").doesNotContain(invalid);
                assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.MAJOR);
            });
        }
    }

    @Test
    public void identifiesUnboundMembersAndKeepsUnrelatedKeysVisible() {
        assertThat(binder("shop.client.retry.limits", "12").bind("shop.client", Options.class).isBound()).isFalse();
        List<Violation> issues = check("""
                Binder.get(environment).bind("shop.client", Options.class);
                """, new ConfigProperty("shop.client.retry.limit", "12", 1),
                new ConfigProperty("shop.client.retry.limits", "12", 2),
                new ConfigProperty("shop.clients.retry.limit", "12", 3));
        assertThat(issues).extracting(Violation::line).containsExactly(2, 3);
        assertThat(issues.getFirst().message()).contains("Retry", "limit", "Binder");
    }

    @Test
    public void unrelatedMapAndForeignBinderDoNotConsumeApplicationSettings() {
        for (String statement : List.of(
                """
                Binder source = new Binder(new MapConfigurationPropertySource(Map.of("other", "unused")));
                source.bind("shop.client", Bindable.mapOf(String.class, Integer.class));
                """,
                """
                custom.Binder source = new custom.Binder();
                source.bind("shop.client", Options.class);
                """)) {
            assertThat(check(statement, new ConfigProperty("shop.client.max-attempts", "3", 1))).hasSize(1);
        }
    }
}
