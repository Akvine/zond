package ru.akvine.zond.services;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.FindingContext;
import ru.akvine.zond.models.FindingContext.Completeness;
import ru.akvine.zond.models.FindingContext.Framework;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.Violation;

/** Калибровка только по проверенной разметке. Скрытие комментариями не является отрицательной меткой. */
public final class ConfidenceCalibration {
    private static final Pattern CODE = Pattern.compile("jr:[0-9]+");
    private static final int MIN_REVIEWS = 30;
    public static final ConfidenceCalibration EMPTY = new ConfidenceCalibration(Map.of(), Map.of());

    public enum Label { TP, FP, FN, TN }
    public record Bucket(String rule, Confidence initial, FindingEvidence.Kind context, Framework framework,
                         Completeness completeness) {
        public Bucket(String rule, Confidence initial, FindingEvidence.Kind context) {
            this(rule, initial, context, null, null);
        }

        public Bucket(String rule, Confidence initial) {
            this(rule, initial, null);
        }

        public String description() {
            StringBuilder description = new StringBuilder();
            if (context != null) {
                description.append(" с основанием ").append(context);
            }
            if (framework != null) {
                description.append(", среда ").append(framework);
            }
            if (completeness != null) {
                description.append(", полнота ").append(completeness);
            }
            return description.toString();
        }

        public boolean reviewed(Metrics metrics) {
            return metrics != null && metrics.tp() + metrics.fp() >= MIN_REVIEWS;
        }
    }
    public record Metrics(int tp, int fp, int fn, int tn) {
        public static final Metrics ZERO = new Metrics(0, 0, 0, 0);

        public Metrics plus(Label label) {
            return switch (label) {
                case TP -> new Metrics(tp + 1, fp, fn, tn);
                case FP -> new Metrics(tp, fp + 1, fn, tn);
                case FN -> new Metrics(tp, fp, fn + 1, tn);
                case TN -> new Metrics(tp, fp, fn, tn + 1);
            };
        }

        public double precision() {
            return (double) tp / (tp + fp);
        }

        public double recall() {
            return (double) tp / (tp + fn);
        }

        public double f1() {
            return (2.0 * tp) / (2.0 * tp + fp + fn);
        }

        // Верхняя граница интервала Уилсона. При малой выборке метку не меняем.
        public double upperPrecision() {
            double n = tp + fp;
            double p = precision();
            double z = 1.96;
            return (p + z * z / (2 * n) + z * Math.sqrt((p * (1 - p) + z * z / (4 * n)) / n))
                    / (1 + z * z / n);
        }
    }

    private final Map<String, Metrics> totals;
    private final Map<Bucket, Metrics> buckets;

    private ConfidenceCalibration(Map<String, Metrics> totals, Map<Bucket, Metrics> buckets) {
        this.totals = Map.copyOf(totals);
        this.buckets = Map.copyOf(buckets);
    }

    public static ConfidenceCalibration load(String path) {
        if (path.isBlank()) {
            return EMPTY;
        }
        Map<String, Metrics> totals = new HashMap<>();
        Map<Bucket, Metrics> buckets = new HashMap<>();
        Set<String> reviewed = new HashSet<>();
        try (BufferedReader reader = Files.newBufferedReader(Path.of(path))) {
            int number = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                number++;
                if (line.isBlank() || line.stripLeading().startsWith("#")) {
                    continue;
                }
                String[] row = line.split("\\t", -1);
                if ((row.length < 4 || row.length > 7) || row[0].isBlank() || !CODE.matcher(row[1]).matches()
                        || !reviewed.add(row[1] + "\t" + row[0])) {
                    throw new IllegalArgumentException("Некорректная или повторная метка в " + path + ", строка " + number);
                }
                try {
                    Label label = Label.valueOf(row[3]);
                    FindingEvidence.Kind context = row.length >= 5 ? FindingEvidence.Kind.valueOf(row[4]) : null;
                    Framework framework = row.length >= 6 ? Framework.valueOf(row[5]) : null;
                    Completeness coverage = row.length == 7 ? Completeness.valueOf(row[6]) : null;
                    if (context == FindingEvidence.Kind.CALIBRATED) {
                        throw new IllegalArgumentException("Для проверки укажите основание до калибровки");
                    }
                    if (context == FindingEvidence.Kind.PARTIAL && coverage != null && coverage != Completeness.LIMITED) {
                        throw new IllegalArgumentException("Для неполного пути ожидается LIMITED");
                    }
                    if (label == Label.TP || label == Label.FP) {
                        Bucket bucket = new Bucket(row[1], Confidence.valueOf(row[2]), context, framework, coverage);
                        buckets.put(bucket, buckets.getOrDefault(bucket, Metrics.ZERO).plus(label));
                    } else if (!row[2].equals("-")) {
                        throw new IllegalArgumentException("Для FN и TN ожидается '-'");
                    }
                    totals.put(row[1], totals.getOrDefault(row[1], Metrics.ZERO).plus(label));
                } catch (IllegalArgumentException invalid) {
                    throw new IllegalArgumentException("Ошибка разметки в " + path + ", строка " + number, invalid);
                }
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Не удалось прочитать разметку " + path, failure);
        }
        return new ConfidenceCalibration(totals, buckets);
    }

    public Map<String, Metrics> metrics() {
        return totals;
    }

    public Confidence target(Bucket bucket, Metrics scores) {
        Confidence initial = bucket.initial();
        if (!bucket.reviewed(scores) || initial == Confidence.SUSPICION) {
            return initial;
        }
        double goal = initial == Confidence.CONFIRMED ? 0.99 : 0.95;
        if (scores.upperPrecision() >= goal) {
            return initial;
        }
        return initial == Confidence.CONFIRMED ? Confidence.PROBABLE : Confidence.SUSPICION;
    }

    /** Проверенная узкая группа важнее общей статистики. Метки разных групп не суммируются. */
    public Bucket select(Violation finding) {
        String rule = finding.ruleCode();
        Confidence initial = finding.confidenceOrDefault();
        FindingEvidence proof = finding.evidence();
        FindingContext context = proof.context();
        Bucket exact = new Bucket(rule, initial, proof.basis(), context.framework(), context.completeness());
        if (exact.reviewed(buckets.get(exact))) {
            return exact;
        }
        // Общая разметка PARTIAL применима к разным основаниям одного ограниченного анализа.
        if (proof.kind() == FindingEvidence.Kind.PARTIAL && proof.basis() != proof.kind()) {
            Bucket partial = new Bucket(rule, initial, proof.kind(), context.framework(), context.completeness());
            if (partial.reviewed(buckets.get(partial))) {
                return partial;
            }
        }
        Bucket framework = new Bucket(rule, initial, proof.kind(), context.framework(), null);
        if (framework.reviewed(buckets.get(framework))) {
            return framework;
        }
        Bucket evidence = new Bucket(rule, initial, proof.kind());
        return evidence.reviewed(buckets.get(evidence)) ? evidence : new Bucket(rule, initial);
    }

    public Violation apply(Violation finding) {
        if (buckets.isEmpty() || finding.evidence().kind() == FindingEvidence.Kind.CALIBRATED) {
            return finding;
        }
        Bucket bucket = select(finding);
        Metrics scores = buckets.get(bucket);
        if (scores == null || target(bucket, scores) == bucket.initial()) {
            return finding;
        }
        String context = bucket.description();
        String reason = "Калибровка " + bucket.initial() + " по проверенным находкам правила" + context + ". Верных "
                + scores.tp() + ", ложных " + scores.fp() + ".";
        return finding.withConfidence(target(bucket, scores))
                .withEvidence(finding.evidence().withReason(FindingEvidence.Kind.CALIBRATED, reason)
                        .withContext(finding.evidence().context().calibrated(bucket.initial())));
    }

    public String signature() {
        if (buckets.isEmpty()) {
            return "";
        }
        boolean changes = buckets.entrySet().stream()
                .anyMatch(entry -> target(entry.getKey(), entry.getValue()) != entry.getKey().initial());
        if (!changes) {
            return "";
        }
        List<String> policy = new ArrayList<>();
        buckets.forEach((key, scores) -> {
            // Даже группа без понижения может заменить более широкое правило с понижением.
            if (key.reviewed(scores)) {
                policy.add(key.rule() + "/" + key.initial() + "/" + key.context() + "/" + key.framework()
                        + "/" + key.completeness() + "/" + target(key, scores) + "/" + scores.tp() + "/" + scores.fp());
            }
        });
        return policy.isEmpty() ? "" : "|" + MethodStore.hash(policy.stream().sorted().toList().toString());
    }

    public List<String> summary() {
        List<String> lines = new ArrayList<>();
        new TreeMap<>(totals).forEach((rule, score) -> lines.add(
                "Разметка " + rule + " · TP " + score.tp() + ", FP " + score.fp() + ", FN " + score.fn()
                        + ", TN " + score.tn() + " · Precision " + percent(score.precision())
                        + ", Recall " + percent(score.recall()) + ", F1 " + percent(score.f1())));
        return lines;
    }

    public static String percent(double value) {
        return Double.isNaN(value) ? "—" : Math.round(1000 * value) / 10.0 + "%";
    }
}
