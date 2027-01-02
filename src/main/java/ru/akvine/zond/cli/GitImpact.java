package ru.akvine.zond.cli;

import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.ScanInsights;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** В прежних файлах координаты сохраняются. Сравниваем кратность, не тексты и не номера строк в других файлах. */
public final class GitImpact {
    private final Map<Key, Integer> known = new HashMap<>();
    private final boolean incomplete;
    private final List<RuleTiming> times;
    private final long nanos;

    public record Key(String rule, Path file, int line, int column, int endLine, int endColumn) {
        public static Key of(Violation finding) {
            FindingEvidence site = finding.evidence();
            return new Key(finding.ruleCode(), finding.file().toAbsolutePath().normalize(),
                    finding.line(), site.column(), site.endLine(), site.endColumn());
        }
    }

    /** Не удерживаем дерево проекта и полные тексты находок первой проверки во время второй. */
    public GitImpact(ScanResult before) {
        for (Violation finding : before.violations()) {
            known.merge(Key.of(finding), 1, Integer::sum);
        }
        incomplete = before.insights().partial() || !before.failedFiles().isEmpty();
        times = before.timings();
        nanos = before.checkNanos();
    }

    public ScanResult select(ScanResult current, Set<Path> changed, int presentFiles) {
        List<Violation> selected = new ArrayList<>();
        Map<Violation, ScanInsights.Detail> details = new IdentityHashMap<>();
        boolean partial = incomplete || current.insights().partial() || !current.failedFiles().isEmpty();
        int indirect = 0;
        for (Violation finding : current.violations()) {
            Key key = Key.of(finding);
            Violation report = finding;
            if (!changed.contains(key.file())) {
                int count = known.getOrDefault(key, 0);
                if (count > 0) {
                    known.put(key, count - 1);
                    continue;
                }
                indirect++;
                String note = partial ? "Возможное влияние изменений Git при неполном сравнении."
                        : "Проблема появилась в неизменённом файле после изменений Git.";
                report = new Violation(finding.errorLevel(), finding.errorType(), finding.ruleCode(), finding.ruleName(),
                        finding.file(), finding.line(), finding.message() + " " + note, finding.confidence(),
                        finding.steps(), finding.evidence());
            }
            selected.add(report);
            ScanInsights.Detail detail = current.insights().details().get(finding);
            if (detail != null) {
                details.put(report, detail);
            }
        }
        List<String> summary = new ArrayList<>(current.insights().summary());
        summary.add("Сравнены два снимка Git. Находок в неизменённых файлах · " + indirect
                + ". Изменено или удалено файлов · " + changed.size() + ".");
        if (incomplete) {
            summary.add("Базовый снимок проверен не полностью. Часть различий может быть связана с ограничениями анализа.");
        }
        ScanInsights insights = new ScanInsights(List.copyOf(summary), Collections.unmodifiableMap(details),
                List.of(), partial);
        Map<String, RuleTiming> timings = new LinkedHashMap<>();
        times.forEach(timing -> timings.put(timing.code(), timing));
        current.timings().forEach(timing -> timings.merge(timing.code(), timing, GitImpact::sum));
        return new ScanResult(current.root(), current.filesCount(), current.rulesCount(), current.disabledRulesCount(),
                List.copyOf(selected), current.suppressedCount(), current.testsSkipped(), current.failedFiles(),
                current.lowConfidenceCount(), List.copyOf(timings.values()), nanos + current.checkNanos(), presentFiles, insights);
    }

    public static RuleTiming sum(RuleTiming before, RuleTiming after) {
        return RuleTiming.sum(before, after);
    }
}
