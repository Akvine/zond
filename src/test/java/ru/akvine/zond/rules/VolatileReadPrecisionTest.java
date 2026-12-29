package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class VolatileReadPrecisionTest {
    private final PossibleNullDereferenceRule rule = new PossibleNullDereferenceRule();

    public static final class Slot {
        public volatile String text = "sample";

        public String current() {
            return text;
        }

        public void clear() {
            text = null;
        }
    }

    @Test
    public void verifiesTheInterleavingOnTwoThreads() throws InterruptedException {
        Slot shared = new Slot();
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch cleared = new CountDownLatch(1);
        Thread writer = Thread.ofPlatform().start(() -> {
            try {
                if (checked.await(5, TimeUnit.SECONDS)) {
                    shared.clear();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                cleared.countDown();
            }
        });
        String snapshot = shared.current();
        assertThat(snapshot).isNotNull();
        checked.countDown();
        assertThat(cleared.await(5, TimeUnit.SECONDS)).isTrue();
        writer.join();
        assertThat(snapshot.length()).isPositive();
        assertThatThrownBy(() -> shared.current().length()).isInstanceOf(NullPointerException.class);
    }

    public record Access(String expression, String getter, String declaration) {
    }

    public static Stream<Access> reads() {
        String getter = "public String getText() { return this.text; }";
        String nullable = "@org.jetbrains.annotations.Nullable ";
        return Stream.of(new Access("box.getText()", nullable + getter, "private"),
                new Access("box.getValue()", nullable + "public String getValue() { return text; }", "private"),
                new Access("box.text()", nullable + "public String text() { return text; }", "private"),
                new Access("alias.getText()", nullable + getter, "private"),
                new Access("box.text", "", nullable + "public"),
                new Access("box.getText()", getter, "private"));
    }

    @ParameterizedTest
    @MethodSource("reads")
    public void guardsApplyToASnapshotButNotTheNextRead(Access access) {
        String source = """
                import java.util.Objects;
                class Reader {
                    public static final class Box {
                        %s volatile String text = "sample";
                        %s
                        public void clear() { text = null; }
                    }
                    public void use(Box box, Runnable signal) {
                        Box alias = box;
                        %s
                    }
                }
                """;
        List<String> checks = List.of(
                "if (# == null) { return; } signal.run(); #.length();",
                "if (# != null) { signal.run(); #.length(); }",
                "if (null != #) { signal.run(); String copy = #; copy.length(); }",
                "if (Objects.nonNull(#)) { signal.run(); #.length(); }",
                "if (Objects.isNull(#)) { return; } signal.run(); #.length();",
                "if (!(# == null)) { signal.run(); String copy = #; copy.length(); }");
        for (String check : checks) {
            String risky = source.formatted(access.declaration(), access.getter(), check.replace("#", access.expression()));
            String safe = source.formatted(access.declaration(), access.getter(),
                    "String local = " + access.expression() + "; " + check.replace("#", "local"));
            assertThat(RuleTests.lines(rule, safe)).as(safe).isEmpty();
            assertThat(RuleTests.check(rule, risky)).as(risky).singleElement().satisfies(issue -> {
                assertThat(issue.message()).contains("volatile", "локальной");
                assertThat(issue.confidence()).isEqualTo(Confidence.PROBABLE);
            });
        }
    }

    @Test
    public void separatesAPossibleResetFromAnObservedNullWrite() {
        String source = """
                class Reader {
                    private volatile String text;
                    @Nullable public String getText() { return text; }
                    public int size() {
                        if (getText() == null) { return 0; }
                        return getText().length();
                    }
                }
                """;
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("volatile");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
        assertThat(RuleTests.lines(rule, source.replace("volatile", "final").replace("String text;", "String text = null;")))
                .isEmpty();
    }

    @Test
    public void requiresTheSameMonitorForReadersAndEveryWriter() {
        String source = """
                class Box {
                    private volatile String text;
                    @Nullable public String getText() { return text; }
                    public synchronized void clear() { text = null; }
                    public synchronized int count() {
                        return getText() == null ? 0 : getText().length();
                    }
                }
                class Reader {
                    public int read(Box box) {
                        synchronized (box) {
                            if (box.getText() == null) { return 0; }
                            return box.getText().length();
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("synchronized (box)", "synchronized (this)"))).containsExactly(13);
        assertThat(RuleTests.lines(rule, source.replace("synchronized void clear", "void clear"))).containsExactly(6, 13);
        assertThat(RuleTests.lines(rule, source.replace("return box.getText()", "box.clear(); return box.getText()")))
                .contains(13);
    }

    @Test
    public void distinguishesOneWayInitializationFromResettableValues() {
        String source = """
                import java.util.Objects;
                class Box {
                    private volatile String text;
                    @Nullable public String getText() { return text; }
                    public void publish(String value) { this.text = Objects.requireNonNull(value); }
                    public int count() {
                        return getText() == null ? 0 : getText().length();
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("Objects.requireNonNull(value)", "value"))).containsExactly(7);
        assertThat(RuleTests.lines(rule, source.replace("private volatile", "public volatile"))).containsExactly(7);
    }

    @Test
    public void partitionDoesNotFreezeTheValueOfAVolatileField() {
        String source = """
                import java.util.*;
                import java.util.stream.Collectors;
                class Slot {
                    private volatile String text;
                    @Nullable public String getText() { return text; }
                    public void setText(String name) { this.text = name; }
                }
                class Reader {
                    public void run(Map<String,Slot> values) {
                        Map<Boolean,List<Slot>> parts = Collections.unmodifiableCollection(values.values()).stream()
                                .collect(Collectors.partitioningBy(x -> x.getText() != null));
                        parts.get(true).stream().sorted(Comparator.comparingInt(Object::hashCode)).forEach(slot -> {
                            String copy = slot.getText();
                            copy.length();
                        });
                    }
                }
                """;
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("volatile");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
        assertThat(RuleTests.lines(rule, source.replace("copy.length();", "if (copy != null) { copy.length(); }"))).isEmpty();
    }
}
