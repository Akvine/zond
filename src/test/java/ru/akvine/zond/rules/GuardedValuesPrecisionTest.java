package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.NULL_ARGUMENT;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE;

public class GuardedValuesPrecisionTest {

    private List<String> methods(String source, FlowAnalysis.Kind kind) {
        List<SourceFile> files = RuleTests.project(Map.of("Usage.java", source));
        return FlowAnalysis.of(files).findings(Set.of(kind)).stream()
                .map(issue -> Nodes.enclosingCallable(issue.finding().node())
                        .map(MethodDeclaration.class::cast).orElseThrow().getNameAsString()).toList();
    }

    @Test
    public void preservesComplementaryGuardOnlyUntilAWrite() {
        String source = """
                import java.util.Objects;
                import org.apache.commons.lang3.StringUtils;
                class Usage {
                    private static final String DEFAULT = "empty";
                    public void both(@Nullable String s, Boolean replace, boolean condition) {
                        if (StringUtils.isBlank(s) && !replace) { return; }
                        if (StringUtils.isBlank(s) && replace) {
                            if (condition) { s = DEFAULT; } else { s = "another"; }
                        }
                        if (!Objects.isNull(s) && condition) { check(s); }
                        s.trim();
                    }
                    public void narrower(@Nullable String s, Boolean replace) {
                        if (StringUtils.isBlank(s) && !replace) { return; }
                        if (Objects.isNull(s) && replace) { s = DEFAULT; }
                        s.trim();
                    }
                    public void combined(@Nullable String s, Boolean replace, Boolean other) {
                        if ((s == null && other) || (s == null && !replace)) { return; }
                        if (s == null && replace) { s = DEFAULT; }
                        read(s);
                    }
                    private int read(String s) { return s.length(); }
                    public void rewrite(@Nullable String s, Boolean replace, boolean flag) {
                        if (s == null && !replace) { return; }
                        replace = flag;
                        if (s == null && replace) { s = DEFAULT; }
                        s.trim();
                    }
                    public void different(@Nullable String s, Boolean replace, Boolean other) {
                        if (s == null && !replace) { return; }
                        if (s == null && other) { s = DEFAULT; }
                        s.trim();
                    }
                    public void partial(@Nullable String s, Boolean replace, boolean enabled) {
                        if (s == null && !replace) { return; }
                        if (s == null && replace && enabled) { s = DEFAULT; }
                        s.trim();
                    }
                    public void reset(@Nullable String s, Boolean replace, @Nullable String input) {
                        if (s == null && !replace) { return; }
                        s = input;
                        if (s == null && replace) { s = DEFAULT; }
                        s.trim();
                    }
                    public void orGuard(@Nullable String s, Boolean replace) {
                        if (s != null || replace) {
                            if (replace) { s = "default"; }
                            s.trim();
                        }
                    }
                }
                """;
        assertThat(methods(source, POSSIBLE_NULL_DEREFERENCE))
                .containsExactlyInAnyOrder("rewrite", "different", "partial", "reset");
        assertThat(methods(source, NULL_ARGUMENT)).isEmpty();
    }

    @Test
    public void enumGuardIsCarriedToCallerOnlyOnNormalReturn() {
        String source = """
                enum Mode { FIRST, SECOND }
                class Usage {
                    private int require(Mode value) {
                        if (value == Mode.FIRST) { return 1; }
                        if (value == Mode.SECOND) { return 2; }
                        throw new IllegalStateException();
                    }
                    private int allow(Mode value) {
                        if (value == Mode.FIRST) { return 1; }
                        return 2;
                    }
                    private void consume(Mode value) { value.name(); }
                    public void valid(@Nullable Mode value) {
                        require(value);
                        consume(value);
                    }
                    public void risk(@Nullable Mode value) {
                        allow(value);
                        consume(value);
                    }
                }
                """;
        assertThat(methods(source, NULL_ARGUMENT)).containsExactly("risk");
    }

    @Test
    public void releaseIsSafeOnlyForTheLockThatProducedTheFlag() {
        String source = """
                import java.util.concurrent.locks.Lock;
                class Usage {
                    private void release(boolean held, Lock lock) {
                        if (held) { lock.unlock(); }
                    }
                    private void unsafe(boolean held, Lock lock) {
                        if (held) { lock.unlock(); }
                        lock.toString();
                    }
                    public void verified() {
                        boolean held = false;
                        Lock lock = null;
                        try {
                            lock = acquire();
                            held = lock.tryLock();
                            finish();
                        } catch (RuntimeException error) {
                            release(held, lock);
                            throw error;
                        } finally {
                            release(held, lock);
                        }
                    }
                    public void wrongLock(Lock other) {
                        boolean held = false;
                        Lock lock = null;
                        try {
                            held = other.tryLock();
                            lock = acquire();
                        } finally { release(held, lock); }
                    }
                    public void reset() {
                        boolean held = false;
                        Lock lock = null;
                        try {
                            lock = acquire();
                            held = lock.tryLock();
                            lock = null;
                        } finally { release(held, lock); }
                    }
                    public void unguarded() {
                        boolean held = false;
                        Lock lock = null;
                        try {
                            lock = acquire();
                            held = lock.tryLock();
                        } finally { unsafe(held, lock); }
                    }
                }
                """;
        assertThat(methods(source, NULL_ARGUMENT)).containsExactlyInAnyOrder("wrongLock", "reset", "unguarded");
    }

    @Test
    public void twoUnprotectedParametersHaveDistinctMessagesEvenOnOneLine() {
        String source = """
                class Usage {
                    public void caller(boolean configured) { use(null, null, configured); }
                    private void use(String left, String right, boolean configured) {
                        if (!configured) {
                            left.trim();
                            right.trim();
                        }
                    }
                }
                """;
        List<SourceFile> files = RuleTests.project(Map.of("Usage.java", source));
        assertThat(FlowAnalysis.of(files).findings(Set.of(NULL_ARGUMENT)))
                .extracting(issue -> issue.finding().message())
                .anySatisfy(message -> assertThat(message).contains("№1", "left"))
                .anySatisfy(message -> assertThat(message).contains("№2", "right"));
    }
}
