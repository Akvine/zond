package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DiscardedArrayCopyRule;
import ru.akvine.zond.rules.logical.DroppedArgumentRule;
import ru.akvine.zond.rules.logical.UnguardedLazyFieldRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ConstructionSafetyAccuracyTest {
    @Test
    public void detectsMiswiredSetterAndIgnoresCorrectCopy() {
        assertThat(RuleTests.lines(new DroppedArgumentRule(), """
                import java.util.Map;
                class Policy {
                    private Map<String, Integer> allowed, denied;
                    public void allow(Map<String, Integer> allowed) { this.allowed = allowed; }
                    public void deny(Map<String, Integer> denied) { this.denied = allowed; }
                    public void fix(Map<String, Integer> denied) { this.denied = denied; }
                }
                """)).containsExactly(5);
    }

    @Test
    public void detectsLostArgumentWhenConstructorUsesAnotherParameterTwice() {
        assertThat(RuleTests.lines(new DroppedArgumentRule(), """
                class Address {
                    private final String city, country;
                    public Address(String city, String country) {
                        this.city = city;
                        this.country = city;
                    }
                }
                """)).containsExactly(5);
    }

    @Test
    public void requiresEvidenceFromBothNameAndTypeAndRejectsFallbacks() {
        assertThat(RuleTests.lines(new DroppedArgumentRule(), """
                class Account {
                    private String name, fallback;
                    public void setName(String name) {
                        if (name == null) { this.name = fallback; }
                        else { this.name = name.trim(); }
                    }
                    public void reset(boolean name) { this.name = fallback; }
                    public void reset(String unused) { this.name = fallback; }
                    @Override public void update(String name) { this.name = fallback; }
                    public void schedule(String name) { Runnable r = () -> { this.name = fallback; }; }
                }
                """)).isEmpty();
    }

    @Test
    public void reportsBothDroppedConstructorParametersAtTheCallSiteOnce() {
        List<Violation> issues = RuleTests.check(new DroppedArgumentRule(), """
                class Bounds {
                    public Bounds(int min, int max, boolean enabled) {}
                    public Bounds(int min, int max) {
                        this(1, 100, true);
                    }
                    public Bounds(int min) { this(min, 100, true); }
                }
                """);
        assertThat(issues).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(4);
            assertThat(issue.message()).contains("min", "max");
        });
    }

    @Test
    public void distinguishesFactoryInputFromLiteralAndDefault() {
        assertThat(RuleTests.lines(new DroppedArgumentRule(), """
                class Notice {
                    public Notice(String message) {}
                    public static Notice lost(String message) { return new Notice("constant"); }
                    public static Notice forward(String message) { return new Notice(message); }
                    public static Notice defaults() { return new Notice("constant"); }
                    public static Notice fallback(String message) {
                        return message.isBlank() ? new Notice("constant") : new Notice(message);
                    }
                }
                """)).containsExactly(3);
    }

    @Test
    public void skipsAmbiguousOverloadsAndVarargs() {
        assertThat(RuleTests.lines(new DroppedArgumentRule(), """
                class Limits {
                    public Limits(int size) {}
                    public Limits(String token) {}
                    public static Limits build(int size) { return new Limits(4); }
                }
                class Flags {
                    public Flags(int number, int... settings) {}
                    public Flags(int number) { this(3, 5); }
                }
                """)).isEmpty();
    }

    @Test
    public void detectsDiscardedSliceEvenWhenElementsArePatched() {
        String body = """
                class Request {
                    private final String[] names;
                    public Request(String[] names) {
                        String[] slice = new String[names.length];
                        System.arraycopy(names, 1, slice, 1, names.length - 1);
                        slice[0] = names[0].trim();
                        this.names = names;
                    }
                }
                """;
        DiscardedArrayCopyRule rule = new DiscardedArrayCopyRule();
        assertThat(RuleTests.lines(rule, body)).containsExactly(7);
        assertThat(RuleTests.lines(rule, body.replace("this.names = names", "this.names = slice"))).isEmpty();
    }

    @Test
    public void recognizesCloneAndArraysFactories() {
        assertThat(RuleTests.lines(new DiscardedArrayCopyRule(), """
                import java.util.Arrays;
                class Record {
                    private byte[] value;
                    public void first(byte[] data) {
                        byte[] copy = data.clone();
                        value = data;
                    }
                    public void second(byte[] data) {
                        byte[] copy = Arrays.copyOf(data, 10);
                        this.value = data;
                    }
                    public void third(byte[] data) {
                        byte[] copy = Arrays.copyOfRange(data, 0, 3);
                        this.value = data;
                    }
                }
                """)).containsExactly(6, 10, 14);
    }

    @Test
    public void doesNotAssumeThatEveryArrayRequiresCopying() {
        assertThat(RuleTests.lines(new DiscardedArrayCopyRule(), """
                class Buffer {
                    private byte[] data;
                    public void borrow(byte[] data) { this.data = data; }
                    public byte[] snapshot(byte[] data) {
                        byte[] snapshot = data.clone();
                        this.data = data;
                        return snapshot;
                    }
                    public void forward(byte[] data) {
                        byte[] copy = data.clone();
                        save(copy);
                        this.data = data;
                    }
                    public void otherInput(byte[] src, byte[] target) {
                        byte[] copy = src.clone();
                        this.data = target;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void rejectsProjectHelpersNamedAfterJdkUtilities() {
        assertThat(RuleTests.lines(new DiscardedArrayCopyRule(), """
                import org.example.Arrays;
                import org.example.System;
                class Buffer {
                    private int[] data;
                    public void copy(int[] input) {
                        int[] helper = Arrays.copyOf(input, 1);
                        int[] target = new int[1];
                        System.arraycopy(input, 0, target, 0, 1);
                        data = input;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void detectsLazyCollectionReadThroughUnrelatedArgumentGuard() {
        String source = """
                import java.util.*;
                class Envelope {
                    protected Map<String, Object> metadata;
                    public void add(String key, Object value) {
                        if (this.metadata == null) { this.metadata = new HashMap<>(); }
                        this.metadata.put(key, value);
                    }
                    @JsonAnySetter public void update(String key, Object value) {
                        if (key.startsWith("attr-")) {
                            metadata.put(key, value);
                        }
                    }
                }
                """;
        UnguardedLazyFieldRule rule = new UnguardedLazyFieldRule();
        assertThat(RuleTests.lines(rule, source)).containsExactly(10);
        assertThat(RuleTests.lines(rule, source.replace("metadata.put(key, value);\n        }",
                "add(key, value);\n        }"))).isEmpty();
    }

    @Test
    public void distinguishesNullGuardsFromParameterGuards() {
        assertThat(RuleTests.lines(new UnguardedLazyFieldRule(), """
                import java.util.*;
                class Events {
                    private List<String> listeners;
                    public void init() { if (null == listeners) { listeners = new ArrayList<>(); } }
                    public void emit(boolean enabled) { if (enabled) { this.listeners.clear(); } }
                    public void clear() { if (listeners != null) { listeners.clear(); } }
                    public void safe() { if (listeners == null) { return; } listeners.clear(); }
                    public void initialized() { init(); listeners.clear(); }
                    public void shadow(List<String> listeners) { listeners.clear(); }
                    public Runnable postponed() { return () -> { listeners.clear(); }; }
                }
                """)).containsExactly(5);
    }

    @Test
    public void excludesConstructorsInitializersAndFrameworkInjection() {
        String source = """
                import java.util.*;
                class Events {
                    private List<String> listeners;
                    public void init() { if (listeners == null) { listeners = new ArrayList<>(); } }
                    public void emit() { listeners.clear(); }
                }
                """;
        UnguardedLazyFieldRule rule = new UnguardedLazyFieldRule();
        for (String initialization : List.of(
                "public Events() { init(); }",
                "{ listeners = new ArrayList<>(); }",
                "@jakarta.annotation.PostConstruct public void boot() { init(); }",
                "private String token = boot(); public String boot() { init(); return \"ready\"; }")) {
            assertThat(RuleTests.lines(rule, source.replace("public void emit", initialization + " public void emit")))
                    .as(initialization).isEmpty();
        }
        assertThat(RuleTests.lines(rule, source.replace("private List", "@Inject private List"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("listeners;", "listeners = new ArrayList<>();"))).isEmpty();
    }

    @Test
    public void excludesHiddenCallsAndDeliberateRecovery() {
        assertThat(RuleTests.lines(new UnguardedLazyFieldRule(), """
                import java.util.*;
                class Session {
                    private List<String> requests;
                    public void init() { if (requests == null) { requests = new ArrayList<>(); } }
                    private void clear() { requests.clear(); }
                    public void close() { try { requests.clear(); } catch (NullPointerException ignored) {} }
                    public void flush() { if (ready()) { requests.clear(); } }
                }
                """)).isEmpty();
    }
}
