package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.VolatileNonAtomicRule;
import ru.akvine.zond.rules.logical.ConstructorFieldReadRule;
import ru.akvine.zond.rules.logical.InvertedNullBranchRule;
import ru.akvine.zond.rules.logical.UnconditionalRecursionRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class ControlFlowPitfallAccuracyTest {
    @Test
    public void checksTheReceiverAndDoesNotCrossAnExitOrDeferredExecution() {
        assertThat(RuleTests.lines(new UnconditionalRecursionRule(), """
                class Worker {
                    Worker delegate;
                    int resolve(Exception failure) {
                        return resolve(failure);
                    }
                    void run() {
                        this.run();
                    }
                    int repeat(int value) {
                        if (value <= 0) {
                            return 0;
                        }
                        return repeat(value - 1);
                    }
                    void send() {
                        delegate.send();
                    }
                    Runnable callback() {
                        return () -> callback();
                    }
                }
                """)).containsExactly(4, 7);
    }

    @Test
    public void resolvesArgumentTypesBeforeReportingCallsWithTheSameName(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("Parser.java"), """
                import java.io.File;
                import java.util.function.Supplier;
                class Parser {
                    String parse(File file) {
                        return parse(file.getAbsoluteFile());
                    }
                    String parse(String name) {
                        return name;
                    }
                    String read(File file) {
                        return read(file.getAbsolutePath());
                    }
                    String read(String name) {
                        return name;
                    }
                    void run(Runnable task) {
                        run(() -> {
                            task.run();
                            return true;
                        });
                    }
                    <T> T run(Supplier<T> task) {
                        return task.get();
                    }
                }
                """);
        SourceFile file = new FileSystemSourceLoader().load(root).sources().getFirst();
        assertThat(new UnconditionalRecursionRule().check(file)).extracting(Violation::line).containsExactly(5);
    }

    @Test
    public void validatesConstructorParametersInsteadOfCheckingUninitializedFields() {
        assertThat(RuleTests.lines(new ConstructorFieldReadRule(), """
                class Queue {
                    int capacity;
                    Queue(int size) {
                        if (size < 1) {
                            throw new IllegalArgumentException();
                        }
                        if (this.capacity > 1024) {
                            throw new IllegalArgumentException();
                        }
                        capacity = Math.max(16, size);
                    }
                    Queue(int size, int max) {
                        if (size > max) {
                            throw new IllegalArgumentException();
                        }
                        capacity = size;
                    }
                    Queue(short size) {
                        this(16);
                        if (capacity > size) {
                            throw new IllegalArgumentException();
                        }
                        capacity = size;
                    }
                }
                class Configured {
                    int size = 10;
                    Configured(int requested) {
                        if (size > requested) {
                            throw new IllegalArgumentException();
                        }
                        size = requested;
                    }
                }
                """)).containsExactly(7);
    }

    @Test
    public void volatilePublicationAloneDoesNotImplyABrokenReadModifyWrite() {
        assertThat(RuleTests.lines(new VolatileNonAtomicRule(), """
                class Timer {
                    private volatile long startedAt;
                    void start() {
                        if (startedAt == 0) {
                            startedAt = System.currentTimeMillis();
                        }
                    }
                    void reset() {
                        startedAt = 0;
                    }
                    long elapsed() {
                        return System.currentTimeMillis() - startedAt;
                    }
                    void shift(long delta) {
                        startedAt = startedAt + delta;
                    }
                }
                """)).containsExactly(15);
    }

    @Test
    public void acceptsAnOpaqueNullableDelegateAndRespectsAnExplicitNonNullContract() {
        assertThat(RuleTests.lines(new InvertedNullBranchRule(), """
                class Sources {
                    String adapt(String value) {
                        return External.fallback(value);
                    }
                    String read(@NotNull String value) {
                        return External.read(value);
                    }
                    String result(String path) {
                        if (path == null) {
                            return adapt(path);
                        } else {
                            return "default";
                        }
                    }
                    String inverted(String path) {
                        if (null != path) {
                            return "default";
                        } else {
                            return read(path);
                        }
                    }
                }
                """)).containsExactly(19);
    }

    @Test
    public void distinguishesAnInvertedFallbackFromIntentionalNullHandling() {
        assertThat(RuleTests.lines(new InvertedNullBranchRule(), """
                class Resources {
                    int count(String path) {
                        int n = 0;
                        for (String line : Library.read(path)) {
                            n++;
                        }
                        return n;
                    }
                    int fallback(String path) {
                        if (path == null) {
                            return 0;
                        }
                        return count(path);
                    }
                    int optional(@Nullable String path) {
                        return Library.value(path);
                    }
                    int analyze(String path) {
                        int rows;
                        if (path == null) {
                            rows = count(path);
                        } else {
                            rows = 5;
                        }
                        return rows;
                    }
                    int other(String path) {
                        if (path != null) {
                            return 1;
                        } else {
                            return fallback(path);
                        }
                    }
                    int nullable(String path) {
                        if (path == null) {
                            return optional(path);
                        } else {
                            return 0;
                        }
                    }
                    int safe(String path) {
                        if (path != null) {
                            return count(path);
                        } else {
                            return 0;
                        }
                    }
                }
                """)).containsExactly(21);
    }
}
