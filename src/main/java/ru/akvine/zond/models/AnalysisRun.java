package ru.akvine.zond.models;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;

/** Владельцем индексов, снимков ресурсов и лимитов служит конкретный запуск сканера. */
public final class AnalysisRun {
    private static final DataKey<AnalysisRun> KEY = new DataKey<>() {};

    private final SourceIndexes indexes = new SourceIndexes();
    private final Map<Path, Optional<Properties>> resources = new ConcurrentHashMap<>();
    private final Optional<AnalysisStatistics> statistics;
    private final int eventLimit;
    private final int contextLimit;
    private final AnalysisCoverage coverage = new AnalysisCoverage();
    public final MethodStore store;

    public AnalysisRun(List<SourceFile> files, MethodStore store, int memoryMb) {
        this(files, store, memoryMb, true);
    }

    public AnalysisRun(List<SourceFile> files, MethodStore store, int memoryMb, boolean insights) {
        this(files, store, memoryMb, insights, source -> TestPaths.isTest(source.path()));
    }

    public AnalysisRun(List<SourceFile> files, MethodStore store, int memoryMb, boolean insights, Predicate<SourceFile> tests) {
        this.store = store;
        long available = Runtime.getRuntime().maxMemory() / (1024 * 1024);
        long budget = memoryMb > 0 ? Math.min(memoryMb, available) : available / 8;
        eventLimit = (int) Math.clamp(budget * 16, 512L, 4096L);
        contextLimit = (int) Math.clamp(budget * 96, 256L, 12_000L);
        statistics = insights ? Optional.of(new AnalysisStatistics(files, tests)) : Optional.empty();
        for (SourceFile file : files) {
            coverage.register(file);
            file.unit().setData(KEY, this);
        }
    }

    public static Optional<AnalysisRun> of(Node node) {
        return node == null
                ? Optional.empty()
                : node.findCompilationUnit()
                        .filter(unit -> unit.containsData(KEY))
                        .map(unit -> unit.getData(KEY));
    }

    public SourceIndexes indexes() {
        return indexes;
    }

    public Optional<Properties> resource(Path path, Function<Path, Optional<Properties>> loader) {
        return resources.computeIfAbsent(path, loader);
    }

    public int eventLimit() {
        return eventLimit;
    }

    public int contextLimit() {
        return contextLimit;
    }

    public boolean partial() {
        return coverage.partial();
    }

    public AnalysisCoverage coverage() {
        return coverage;
    }

    public static void failed(Node method) {
        limit(method, "Ошибка интерпретации метода");
    }

    public void cause(Violation issue, Node origin) {
        if (origin != null) {
            statistics.ifPresent(stats -> stats.cause(issue, origin));
        }
    }

    public String cause(Violation issue) {
        return statistics.map(stats -> stats.cause(issue)).orElse("");
    }

    public static void visit(Node method) {
        of(method).flatMap(run -> run.statistics).ifPresent(stats -> stats.visit(method));
    }

    public static void limit(Node method, String reason) {
        of(method).ifPresent(run -> {
            run.coverage.limit(method, reason);
            run.statistics.ifPresent(stats -> stats.limit(method, reason));
        });
    }

    public void count(String key) {
        statistics.ifPresent(stats -> stats.count(key));
    }

    public List<String> summary() {
        return statistics.map(AnalysisStatistics::summary).orElseGet(List::of);
    }
}
