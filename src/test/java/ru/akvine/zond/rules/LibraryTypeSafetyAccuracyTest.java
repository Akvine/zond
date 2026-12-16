package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IncompatibleTypesRule;
import ru.akvine.zond.rules.logical.NullVarargsArrayRule;
import ru.akvine.zond.rules.logical.TextContentEqualityRule;
import ru.akvine.zond.rules.performance.UnnecessaryBoxingRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.RuleTests.lines;

public class LibraryTypeSafetyAccuracyTest {
    @Test
    public void separatesClassTokensFromClassNames() {
        String source = """
                import java.util.Map;
                class Registry {
                    Map<Class<?>, Object> services;
                    public void lookup(Class<?> token, String name) {
                        services.get(name);
                        services.containsKey(token);
                        services.remove(String.class);
                        services.getOrDefault(name, null);
                    }
                }
                """;
        assertThat(lines(new IncompatibleTypesRule(), source)).containsExactly(5, 8);
    }

    @Test
    public void checksBothKeyAndValuePositionsOfMapOperations() {
        String source = """
                import java.util.*;
                import java.util.concurrent.*;
                class Cache {
                    public void update(ConcurrentMap<String, Long> counters, Map<String, Long> changes) {
                        counters.get(changes);
                        counters.putAll(changes);
                        counters.containsValue(changes);
                        counters.remove("hits", 42);
                        counters.remove("hits", 42L);
                        counters.containsKey("hits");
                        counters.remove(String.class);
                    }
                }
                """;
        assertThat(lines(new IncompatibleTypesRule(), source)).containsExactly(5, 7, 8, 11);
    }

    @Test
    public void skipsWildcardsObjectAndIndexRemoval(@TempDir Path root) throws IOException {
        SourceFile source = load(root, """
                import java.util.*;
                class Index {
                    public void use(List<String> labels, Set<?> items, Map<? super String, Object> metadata,
                                    byte position, char next, Object unknown) {
                        labels.remove(position);
                        labels.remove(next);
                        labels.remove(1);
                        labels.remove(Integer.valueOf(1));
                        labels.contains(unknown);
                        items.contains(1);
                        metadata.containsKey(2L);
                        metadata.containsValue(labels);
                    }
                }
                """);
        assertThat(new IncompatibleTypesRule().check(source)).extracting(Violation::line).containsExactly(8);
    }

    @Test
    public void skipsCustomMapsAndGenericTypeParameters() {
        String source = """
                import other.Map;
                class Store {
                    public <String> void check(Map<Long, Long> table, java.util.List<String> values) {
                        table.get("id");
                        values.contains(1L);
                    }
                }
                """;
        assertThat(lines(new IncompatibleTypesRule(), source)).isEmpty();
    }

    @Test
    public void distinguishesNestedAndFullyQualifiedProjectTypesWithoutClasspath() {
        String source = """
                class Store {
                    public static class Map<K, V> {
                        public V get(Object key) { return null; }
                    }
                    public void check(Map<Long, Long> local, other.Map<Long, Long> foreign,
                                      java.util.Map<Long, String> ids, java.util.Map<other.Class, String> custom) {
                        local.get("id");
                        foreign.get("id");
                        ids.get("id");
                        custom.get("id");
                    }
                }
                """;
        assertThat(lines(new IncompatibleTypesRule(), source)).containsExactly(9);
    }

    @Test
    public void distinguishesUnrelatedLibraryResultsFromStringSupertypes(@TempDir Path root) throws IOException {
        SourceFile source = load(root, """
                import java.io.Serializable;
                import java.util.function.Supplier;
                class Check {
                    public void check(Supplier<Runnable> jobs, Supplier<String> labels, Object input,
                                      Comparable<String> comparable, Serializable serializable) {
                        "busy".equals(jobs.get());
                        "busy".equals(labels.get());
                        "busy".equals(input);
                        "busy".equals(comparable);
                        "busy".equals(serializable);
                    }
                }
                """);
        assertThat(new IncompatibleTypesRule().check(source)).extracting(Violation::line).containsExactly(6);
    }

    @Test
    public void checksEnumAndNumericGetterResultsAtDomainBoundaries(@TempDir Path root) throws IOException {
        SourceFile source = load(root, """
                import java.util.List;
                class Check {
                    public enum State {
                        READY;
                        public String value() { return name(); }
                    }
                    public State state() { return State.READY; }
                    public Integer code() { return 7; }
                    public void check(List<String> codes) {
                        State.READY.value().equals(state());
                        State.READY.equals(state());
                        State.READY.value().equals(state().value());
                        codes.contains(code());
                        codes.contains(code().toString());
                    }
                }
                """);
        assertThat(new IncompatibleTypesRule().check(source)).extracting(Violation::line).containsExactly(10, 13);
    }

    @Test
    public void warnsAboutTextContractWithoutClaimingDefiniteInequality(@TempDir Path root) throws IOException {
        SourceFile source = load(root, """
                class Check {
                    public CharSequence title() { return new StringBuilder("ok"); }
                    public void check(String expected, CharSequence input) {
                        expected.equals(title());
                        expected.equals(input);
                        expected.contentEquals(title());
                        CharSequence known = "ok";
                        expected.equals(known);
                        if (input instanceof String && expected.equals(input)) {
                            return;
                        }
                    }
                }
                """);
        assertThat(new TextContentEqualityRule().check(source)).extracting(Violation::line).containsExactly(4, 5);
        assertThat(new IncompatibleTypesRule().check(source)).isEmpty();
    }

    @Test
    public void recognizesNettyTextOnlyWithMatchingOwner() {
        String source = """
                import io.netty.util.AsciiString;
                class Header {
                    public void check(AsciiString expected, CharSequence value, AsciiString known) {
                        expected.equals(value);
                        expected.equals("identity");
                        expected.equals(known);
                        expected.contentEquals(value);
                    }
                }
                """;
        assertThat(lines(new TextContentEqualityRule(), source)).containsExactly(4, 5);
        assertThat(lines(new TextContentEqualityRule(), source.replace("io.netty.util", "other"))).isEmpty();
    }

    @Test
    public void followsVarargsIntoConstructorAndDistinguishesElementNull(@TempDir Path root) throws IOException {
        SourceFile source = load(root, """
                class Check {
                    public Check(String label, String... aliases) {
                        if (aliases.length > 0) { System.out.println(label); }
                    }
                    public static Check create(String label, String... aliases) {
                        return new Check(label, aliases);
                    }
                    public void use() {
                        create("a", null);
                        new Check("b", (null));
                        create("c", (String) null);
                        create("d", (String[]) null);
                        create("e", "value", null);
                        create("f");
                        create(null);
                    }
                }
                """);
        assertThat(new NullVarargsArrayRule().check(source)).extracting(Violation::line).containsExactly(9, 10);
    }

    @Test
    public void excludesGuardedReassignedAndUnusedArrays() {
        String source = """
                class Aliases {
                    public void guarded(String... names) {
                        if (names == null) { return; }
                        for (String name : names) { System.out.println(name); }
                    }
                    public int size(String... names) { return names == null ? 0 : names.length; }
                    public void reset(String... names) {
                        names = new String[1];
                        System.out.println(names[0]);
                    }
                    public void unused(String... names) { }
                    public void check() {
                        guarded(null);
                        size(null);
                        reset(null);
                        unused(null);
                    }
                }
                """;
        assertThat(lines(new NullVarargsArrayRule(), source)).isEmpty();
    }

    @Test
    public void checksIterationAndJavaArraysWithoutConfusingMultipleArguments() {
        String source = """
                import java.util.Arrays;
                class Aliases {
                    public void print(String... names) {
                        for (String name : names) { System.out.println(name); }
                    }
                    public void use() {
                        print(null);
                        Arrays.asList(null);
                        Arrays.asList((String) null);
                        Arrays.asList("x", null);
                        print("x", null);
                    }
                }
                """;
        assertThat(lines(new NullVarargsArrayRule(), source)).containsExactly(7, 8);
    }

    @Test
    public void reportsOnlyStringParsingWithImmediateUnboxing() {
        String source = """
                class Options {
                    boolean active;
                    public long parse(String input) {
                        boolean enabled = Boolean.valueOf(System.getProperty("enabled", "true"));
                        int count = Integer.valueOf(input, 16);
                        this.active = Boolean.valueOf(input);
                        if (Boolean.valueOf(input)) { return 1L; }
                        double fraction = Double.valueOf(input).doubleValue();
                        return Long.valueOf(input);
                    }
                }
                """;
        assertThat(lines(new UnnecessaryBoxingRule(), source)).containsExactly(4, 5, 6, 7, 8, 9);
    }

    @Test
    public void skipsBoxedResultsAndPrimitiveOverloads() {
        String source = """
                class Options {
                    public Integer parse(String input) {
                        Boolean enabled = Boolean.valueOf(input);
                        int count = Integer.valueOf(42);
                        boolean active = Boolean.valueOf(true);
                        Object object = Integer.valueOf(input);
                        return Integer.valueOf(input);
                    }
                }
                """;
        assertThat(lines(new UnnecessaryBoxingRule(), source)).isEmpty();
    }

    @Test
    public void skipsAnUnrelatedValueOfMethod() {
        String source = """
                class Boolean {
                    public static boolean valueOf(String value) { return !value.isEmpty(); }
                    public boolean enabled(String value) { return Boolean.valueOf(value); }
                }
                """;
        assertThat(lines(new UnnecessaryBoxingRule(), source)).isEmpty();
    }

    public SourceFile load(Path root, String source) throws IOException {
        Files.writeString(root.resolve("Check.java"), source);
        return new FileSystemSourceLoader().load(root).sources().getFirst();
    }
}
