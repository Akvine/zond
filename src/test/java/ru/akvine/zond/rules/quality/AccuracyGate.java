package ru.akvine.zond.rules.quality;

import ru.akvine.zond.services.ConfidenceCalibration;
import ru.akvine.zond.services.ConfidenceCalibration.Metrics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** В CI используется сохранённый результат контрольной сборки на таком же исполнителе и на тех же входах. */
public final class AccuracyGate {
    private static final int RUNS = 5;

    private AccuracyGate() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("Укажите папку отчёта accuracyGate");
        }
        Path output = Files.createDirectories(Path.of(args[0])).toRealPath();
        String selected = System.getProperty("zond.gate.corpus", "").trim();
        if (!selected.isEmpty()) {
            evaluate(AccuracyCorpus.load(Path.of(selected)), output);
            return;
        }
        Path generated = Files.createTempDirectory(output, "generated-");
        try {
            evaluate(RuntimeLabels.generate(generated), output);
        } finally {
            try (Stream<Path> paths = Files.walk(generated)) {
                for (Path own : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(own);
                }
            }
        }
    }

    public static AccuracySnapshot baseline(Path output) throws IOException {
        String reference = System.getProperty("zond.gate.reference", "").trim();
        if (reference.isEmpty()) {
            return null;
        }
        Path file = Path.of(reference).toRealPath();
        for (String name : List.of("current.tsv", "performance.tsv", "metrics.tsv", "regressions.txt")) {
            Path target = output.resolve(name);
            if (Files.exists(target) && Files.isSameFile(file, target)) {
                throw new IllegalArgumentException("Эталон должен храниться отдельно от результатов проверяемой сборки");
            }
        }
        return AccuracySnapshot.read(file);
    }

    public static void evaluate(AccuracyCorpus corpus, Path output) throws Exception {
        AccuracySnapshot reference = baseline(output);
        AccuracyRunner scanner = new AccuracyRunner(corpus);
        Map<String, Boolean> warm = scanner.run();
        if (!warm.equals(scanner.run())) {
            throw new IllegalStateException("Два предварительных запуска вернули разные метки");
        }
        List<ScanPerformance> samples = new ArrayList<>();
        for (int i = 0; i < RUNS; i++) {
            samples.add(ScanPerformance.measure(scanner, warm));
        }
        AccuracySnapshot current = AccuracySnapshot.of(corpus, warm, ScanPerformance.median(samples));
        if (!AccuracyCorpus.digest(corpus.source(), corpus.source().getParent().resolve("cases.tsv")).equals(corpus.digest())) {
            throw new IllegalStateException("Входные данные изменились во время проверки");
        }
        current.write(output.resolve("current.tsv"));
        performance(output, samples);
        metrics(output, current.metrics(corpus));
        List<String> problems = current.regressions(reference);
        Files.write(output.resolve("regressions.txt"), problems);
        System.out.println("SHA-256 " + current.digest());
        System.out.println("Медианы " + current.resources());
        if (reference == null) {
            System.out.println("Эталон не задан. Проверены все метки. Сравнение времени и памяти доступно с -PzondGateReference.");
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Обнаружены регрессии " + problems);
        }
    }

    public static void performance(Path output, List<ScanPerformance> samples) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("wall_ns\tcpu_ns\tallocated_bytes\tpeak_heap_bytes");
        for (ScanPerformance sample : samples) {
            lines.add(sample.wallNanos() + "\t" + sample.cpuNanos() + "\t" + sample.allocatedBytes()
                    + "\t" + sample.peakHeapBytes());
        }
        Files.write(output.resolve("performance.tsv"), lines);
    }

    public static void metrics(Path output, Map<String, Metrics> metrics) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("family\tTP\tFP\tFN\tTN\tprecision\trecall\tf1");
        metrics.forEach((family, scores) -> lines.add(family + "\t" + scores.tp() + "\t" + scores.fp() + "\t"
                + scores.fn() + "\t" + scores.tn() + "\t" + ConfidenceCalibration.percent(scores.precision())
                + "\t" + ConfidenceCalibration.percent(scores.recall()) + "\t" + ConfidenceCalibration.percent(scores.f1())));
        Files.write(output.resolve("metrics.tsv"), lines);
        lines.forEach(System.out::println);
    }
}
