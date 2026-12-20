package ru.akvine.zond.services;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import ru.akvine.zond.models.IndexProfile;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.services.ConfidenceCalibration.Metrics;

/** Отчёт не включает тексты исходников. Метрики берутся из независимой разметки. */
public final class RuleQualityReport {
    private RuleQualityReport() {}

    public static void write(Path file, ScanResult result, Map<String, Metrics> labels) {
        if (!file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".html")) {
            throw new IllegalArgumentException("Для zond.report.quality укажите файл .html");
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, render(result, labels), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException("Не удалось записать показатели правил в " + file, error);
        }
    }

    public static String render(ScanResult result, Map<String, Metrics> labels) throws IOException {
        Map<String, Long> counts = result.violations().stream()
                .collect(Collectors.groupingBy(Violation::ruleCode, Collectors.counting()));
        StringBuilder rows = new StringBuilder();
        StringBuilder indexes = new StringBuilder();
        int measured = 0;
        for (RuleTiming timing : result.timings()) {
            Metrics score = labels.get(timing.code());
            if (score != null) {
                measured++;
            }
            rows.append("<tr><td>").append(escape(timing.code())).append("</td><td>")
                    .append(escape(timing.name())).append("</td>");
            cell(rows, counts.getOrDefault(timing.code(), 0L).toString());
            cell(rows, decimal(timing.nanos() / 1e6));
            cell(rows, timing.allocatedBytes() < 0 ? "—" : decimal(timing.allocatedBytes() / 1048576.0));
            cell(rows, decimal(timing.ownNanos() / 1e6));
            cell(rows, decimal(timing.indexNanos() / 1e6));
            cell(rows, decimal(timing.waitingNanos() / 1e6));
            cell(rows, timing.ownBytes() < 0 ? "—" : decimal(timing.ownBytes() / 1048576.0));
            for (IndexProfile.Timing index : timing.indexes()) {
                indexes.append("<tr>");
                cell(indexes, escape(timing.code()));
                cell(indexes, escape(index.name()));
                cell(indexes, Integer.toString(index.builds()));
                cell(indexes, decimal(index.nanos() / 1e6));
                cell(indexes, decimal(index.waitingNanos() / 1e6));
                cell(indexes, index.allocatedBytes() < 0 ? "—" : decimal(index.allocatedBytes() / 1048576.0));
                indexes.append("</tr>\n");
            }
            cell(rows, score == null ? "—" : ConfidenceCalibration.percent(score.precision()));
            cell(rows, score == null ? "—" : ConfidenceCalibration.percent(score.recall()));
            cell(rows, score == null ? "—" : ConfidenceCalibration.percent(score.f1()));
            cell(rows, score == null ? "—" : score.tp() + " / " + score.fp() + " / " + score.fn() + " / " + score.tn());
            rows.append("</tr>\n");
        }
        try (java.io.InputStream template = RuleQualityReport.class.getResourceAsStream("/quality.html")) {
            if (template == null) {
                throw new IOException("Отсутствует шаблон quality.html");
            }
            return new String(template.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("{status}", result.insights().partial() ? "Анализ неполный" : "Проверка завершена")
                    .replace("{rules}", Integer.toString(result.timings().size()))
                    .replace("{measured}", Integer.toString(measured))
                    .replace("{total}", Integer.toString(result.violations().size()))
                    .replace("{indexes}", indexes.toString())
                    .replace("{rows}", rows.toString());
        }
    }

    public static void cell(StringBuilder rows, String value) {
        rows.append("<td>").append(value).append("</td>");
    }

    public static String decimal(double number) {
        return String.format(Locale.ROOT, "%.2f", number);
    }

    public static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
