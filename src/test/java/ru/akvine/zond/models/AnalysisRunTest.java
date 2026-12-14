package ru.akvine.zond.models;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.ResourceProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class AnalysisRunTest {
    @TempDir
    Path root;

    @Test
    public void disabledStatisticsPreserveLimitsAndFailureFlag() {
        SourceFile source = sample();
        AnalysisRun quiet = run(source, false);
        AnalysisRun.visit(source.unit());
        AnalysisRun.failed(source.unit());
        quiet.count("requests");

        assertThat(quiet.partial()).isTrue();
        assertThat(quiet.summary()).isEmpty();
        AnalysisRun verbose = run(source, true);
        assertThat(verbose.partial()).isFalse();
        assertThat(verbose.eventLimit()).isEqualTo(quiet.eventLimit());
        assertThat(verbose.contextLimit()).isEqualTo(quiet.contextLimit());
        AnalysisRun.visit(source.unit());
        assertThat(verbose.summary().getFirst()).endsWith(" 1");
    }

    @Test
    public void indexIsSharedOnlyWithinItsModuleAndRun() throws Exception {
        SourceFile source = sample();
        run(source, false);
        List<SourceFile> module = List.of(source);
        PerSources<Object> index = new PerSources<>();
        AtomicInteger builds = new AtomicInteger();
        List<Future<Object>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 80; i++) {
                results.add(pool.submit(() -> index.get(module, ignored -> {
                    builds.incrementAndGet();
                    return new Object();
                })));
            }
        }
        Object first = results.getFirst().get();
        for (Future<Object> result : results) {
            assertThat(result.get()).isSameAs(first);
        }
        assertThat(builds).hasValue(1);
        assertThat(index.get(new ArrayList<>(module), ignored -> new Object())).isNotSameAs(first);
        run(source, false);
        assertThat(index.get(module, ignored -> new Object())).isNotSameAs(first);
    }

    @Test
    public void failedBuilderCanRetryAndReadAnotherIndex() {
        SourceFile source = sample();
        run(source, false);
        PerSources<String> outer = new PerSources<>();
        PerSources<String> inner = new PerSources<>();
        List<SourceFile> files = List.of(source);
        assertThatThrownBy(() -> outer.get(files, ignored -> {
            throw new IllegalStateException("failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(outer.get(files, module -> inner.get(module, ignored -> "ready"))).isEqualTo("ready");
    }

    @Test
    public void subsequentScanObservesUpdatedResourceAtSamePath() throws IOException {
        Path config = root.resolve("custom.properties");
        Files.writeString(config, "name=first");
        assertThat(readProperty()).contains("first");
        Files.writeString(config, "name=second");
        assertThat(readProperty()).contains("second");
        Files.writeString(config, "name=" + (char) 92 + "uXXXX");
        assertThat(readProperty()).isEmpty();
        Files.writeString(config, "name=recovered");
        assertThat(readProperty()).contains("recovered");
    }

    public Optional<String> readProperty() {
        SourceFile source = sample();
        run(source, false);
        MethodCallExpr call = source.unit()
                .findFirst(MethodCallExpr.class, method -> method.getNameAsString().equals("getProperty"))
                .orElseThrow();
        return ResourceProperties.textOf(call);
    }

    public AnalysisRun run(SourceFile source, boolean statistics) {
        return new AnalysisRun(List.of(source), new MethodStore(root, null, 64), 64, statistics);
    }

    public SourceFile sample() {
        Path path = root.resolve("Sample.java");
        CompilationUnit unit = StaticJavaParser.parse("""
                class Sample {
                    String read(java.util.Properties props) throws Exception {
                        props.load(getClass().getResourceAsStream("custom.properties"));
                        return props.getProperty("name");
                    }
                }
                """);
        unit.setStorage(path);
        return new SourceFile(path, unit);
    }
}
