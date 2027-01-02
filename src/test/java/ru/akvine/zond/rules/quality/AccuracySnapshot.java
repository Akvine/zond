package ru.akvine.zond.rules.quality;

import ru.akvine.zond.rules.quality.AccuracyCorpus.Case;
import ru.akvine.zond.services.ConfidenceCalibration.Label;
import ru.akvine.zond.services.ConfidenceCalibration.Metrics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Одно решение на размеченную единицу. Перестановка новых и старых ошибок не может скрыться в средних. */
public record AccuracySnapshot(String digest, String environment, ScanPerformance resources, Map<String, Label> results) {
    private static final String VERSION = "zond-quality-1";

    public AccuracySnapshot {
        results = Map.copyOf(results);
        if (results.isEmpty() || environment.isBlank() || !digest.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Недостаточно данных для сравнения");
        }
    }

    public static AccuracySnapshot of(AccuracyCorpus corpus, Map<String, Boolean> observed, ScanPerformance resources) {
        Map<String, Label> results = new TreeMap<>();
        for (Case sample : corpus.cases()) {
            Boolean found = observed.get(sample.id());
            if (found == null) {
                throw new IllegalArgumentException("Отсутствует результат для " + sample.id());
            }
            results.put(sample.id(), sample.positive() ? (found ? Label.TP : Label.FN) : (found ? Label.FP : Label.TN));
        }
        return new AccuracySnapshot(corpus.digest(), ScanPerformance.environment(), resources, results);
    }

    public Map<String, Metrics> metrics(AccuracyCorpus corpus) {
        Map<String, Metrics> totals = new TreeMap<>();
        for (Case sample : corpus.cases()) {
            totals.compute(sample.family(), (family, prior) ->
                    (prior == null ? Metrics.ZERO : prior).plus(results.get(sample.id())));
        }
        return totals;
    }

    public void write(Path path) throws IOException {
        List<String> rows = new ArrayList<>();
        rows.add(VERSION);
        rows.add(digest);
        rows.add(environment);
        rows.add(resources.wallNanos() + "\t" + resources.cpuNanos() + "\t"
                + resources.allocatedBytes() + "\t" + resources.peakHeapBytes());
        new TreeMap<>(results).forEach((key, result) -> rows.add(key + "\t" + result));
        Files.writeString(path, String.join("\n", rows) + "\n");
    }

    public static AccuracySnapshot read(Path path) throws IOException {
        List<String> rows = Files.readAllLines(path);
        if (rows.size() < 5 || !VERSION.equals(rows.getFirst())) {
            throw new IllegalArgumentException("Неизвестный формат эталона " + path);
        }
        String[] times = rows.get(3).split("\t", -1);
        if (times.length != 4) {
            throw new IllegalArgumentException("В эталоне нужны замеры времени и памяти");
        }
        ScanPerformance data = new ScanPerformance(Long.parseLong(times[0]), Long.parseLong(times[1]),
                Long.parseLong(times[2]), Long.parseLong(times[3]));
        Map<String, Label> results = new TreeMap<>();
        for (int i = 4; i < rows.size(); i++) {
            String[] row = rows.get(i).split("\t", -1);
            if (row.length != 2 || row[0].isBlank() || results.put(row[0], Label.valueOf(row[1])) != null) {
                throw new IllegalArgumentException("Повреждённая или повторная запись эталона, строка " + (i + 1));
            }
        }
        return new AccuracySnapshot(rows.get(1), rows.get(2), data, results);
    }

    public List<String> regressions(AccuracySnapshot baseline) {
        List<String> errors = new ArrayList<>();
        if (baseline != null) {
            if (!digest.equals(baseline.digest) || !results.keySet().equals(baseline.results.keySet())) {
                throw new IllegalArgumentException("Наборы примеров или их разметка различаются");
            }
            if (!environment.equals(baseline.environment)) {
                throw new IllegalArgumentException("Окружение JVM изменилось, требуется сопоставимый эталон");
            }
            errors.addAll(resources.regressions(baseline.resources));
        }
        new TreeMap<>(results).forEach((id, now) -> {
            Label prior = baseline == null ? (positive(now) ? Label.TP : Label.TN) : baseline.results.get(id);
            if (positive(now) != positive(prior)) {
                throw new IllegalArgumentException("Изменена ожидаемая метка " + id);
            }
            if (now == Label.FN && prior == Label.TP || now == Label.FP && prior == Label.TN) {
                errors.add(id + " · " + prior + " → " + now);
            }
        });
        return errors;
    }

    public static boolean positive(Label label) {
        return label == Label.TP || label == Label.FN;
    }
}
