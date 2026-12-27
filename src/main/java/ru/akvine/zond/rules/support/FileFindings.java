package ru.akvine.zond.rules.support;

import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.YamlNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Вычисляет связанные замечания за один проход. Метаданные и фильтрацию сохраняет правило, которое их выдаёт. */
public final class FileFindings<K extends Enum<K>> {
    public record Finding(Path file, int line, String message) {
    }

    private final Map<K, List<Finding>> findings;

    public FileFindings(Class<K> type) {
        this.findings = new EnumMap<>(type);
    }

    public void add(K kind, Path file, YamlNode node, String message) {
        add(kind, file, node.line(), message);
    }

    public void add(K kind, Path file, XmlElement element, String message) {
        add(kind, file, element.line(), message);
    }

    public void add(K kind, Path file, int line, String message) {
        findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(new Finding(file, line, message));
    }

    public void report(Review scan, K kind) {
        for (Finding finding : findings.getOrDefault(kind, List.of())) {
            scan.report(finding.file(), finding.line(), finding.message());
        }
    }
}
