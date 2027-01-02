package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class SupplierResultPrecisionTest {
    private static final String SINGLETON = """
            package org.springframework.util.function;
            import java.util.function.Supplier;
            public class SingletonSupplier<T> implements Supplier<T> {
                private final Supplier<T> delegate;
                public SingletonSupplier(Supplier<T> delegate) { this.delegate = delegate; }
                public static <T> SingletonSupplier<T> of(Supplier<T> delegate) {
                    return new SingletonSupplier<>(delegate);
                }
                public @Nullable T get() { return delegate.get(); }
            }
            """;
    private static final String CLIENT = """
            package service;
            import java.util.function.Supplier;
            import org.springframework.util.function.SingletonSupplier;
            public class Service {
                private final Supplier<String> source = SingletonSupplier.of(%s);
                public String value() { return this.source.get(); }
                public int use() { return value().length(); }
                %s
            }
            """;
    private static final String MARKED = "@org.jspecify.annotations.NullMarked package service;";

    public Map<String, String> project(String directory, String factory, String method) {
        return Map.of("library/SingletonSupplier.java", SINGLETON, "client/service/Service.java",
                CLIENT.formatted(factory, method), directory + "/package-info.java", MARKED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"() -> \"stable\"", "String::new", "this::name", "() -> this.name()"})
    public void supplierAdoptsItsBoundNonNullFactory(String factory) {
        String method = "public String name() { return System.getProperty(\"key\", \"default\"); }";
        assertThat(RuleTests.checkProject(new PossibleNullDereferenceRule(),
                project("client/service", factory, method))).isEmpty();
    }

    @Test
    public void nullableAndUnknownSourcesDoNotLoseTheOriginalWarning() {
        for (String method : new String[]{
                "@Nullable public String name() { return input(); }",
                "@org.jspecify.annotations.NullUnmarked public String name() { return input(); }",
                "public String name() { return flag ? input() : null; }"
        }) {
            assertThat(RuleTests.checkProject(new PossibleNullDereferenceRule(),
                    project("client/service", "this::name", method)))
                    .as(method).extracting(Violation::line).contains(7);
        }
        assertThat(RuleTests.checkProject(new PossibleNullDereferenceRule(),
                project("other/service", "this::name", "public String name() { return input(); }")))
                .extracting(Violation::line).contains(7);
    }

    @Test
    public void explicitFactoryContractsAlsoApplyWithoutAPackageDefault() {
        assertThat(RuleTests.checkProject(new PossibleNullDereferenceRule(),
                project("other/service", "this::name", "@NonNull public String name() { return input(); }")))
                .isEmpty();
    }

    @Test
    public void sameSpellingDoesNotGrantSpringContractsToUserTypes() {
        String local = SINGLETON.replace("org.springframework.util.function", "alternative");
        String source = CLIENT.formatted("() -> \"ok\"", "")
                .replace("org.springframework.util.function", "alternative");
        assertThat(RuleTests.checkProject(new PossibleNullDereferenceRule(),
                Map.of("lib/SingletonSupplier.java", local, "client/Service.java", source)))
                .extracting(Violation::line).contains(7);
    }

    @Test
    public void aPlainSupplierCanReturnANullValueThroughAnAlias() {
        String source = """
                import java.util.function.Supplier;
                class Client {
                    public void use() {
                        Supplier<String> empty = () -> null;
                        Supplier<String> alias = empty;
                        alias.get().length();
                        Supplier<String> safe = () -> "ok";
                        safe.get().length();
                    }
                }
                """;
        assertThat(RuleTests.lines(new AlwaysNullDereferenceRule(), source)).containsExactly(6);
    }

    @Test
    public void assignmentsAndConditionalSourcesDoNotProveDefiniteNull() {
        String source = """
                import java.util.function.Supplier;
                class Client {
                    public void use(boolean enabled) {
                        Supplier<String> changed = () -> null;
                        changed = () -> "later";
                        changed.get().length();
                        Supplier<String> dynamic = () -> enabled ? "ready" : null;
                        dynamic.get().length();
                    }
                }
                """;
        assertThat(RuleTests.lines(new AlwaysNullDereferenceRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new PossibleNullDereferenceRule(), source)).containsExactly(8);
    }
}
