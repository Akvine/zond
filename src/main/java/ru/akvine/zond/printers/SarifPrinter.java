package ru.akvine.zond.printers;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import ru.akvine.zond.config.ZondVersion;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.ScanInsights.Detail;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;

/**
 * Отчет в формате SARIF 2.1.0: его понимают GitHub Code Scanning, GitLab, Azure DevOps и IDE -
 * находки показываются прямо в коде и в pull request.
 */
@RequiredArgsConstructor
public class SarifPrinter implements Printer {
    private static final String SCHEMA = "https://json.schemastore.org/sarif-2.1.0.json";
    private static final String VERSION = "2.1.0";
    private static final String TOOL_NAME = "Zond";

    // Корень проверенного проекта: по нему приемник отчета находит файлы у себя
    private static final String SOURCE_ROOT = "%SRCROOT%";

    // В SARIF три уровня: два самых строгих у zond - ошибка, средний - предупреждение, остальные - замечание
    private static final String ERROR = "error";
    private static final String WARNING = "warning";
    private static final String NOTE = "note";

    private static final String INDENT = "  ";

    private final Path reportFile;
    // Показывать ли уверенность находок
    private final boolean showConfidence;

    public SarifPrinter(Path reportFile) {
        this(reportFile, true);
    }

    @Override
    public void print(ScanResult result) {
        ReportFiles.write(reportFile, render(result), result);
    }

    /**
     * @return тот же отчет текстом, без записи в файл: его отдает на скачивание страница Zond в браузере
     */
    public String render(ScanResult result) {
        // Правило описывается один раз, находки ссылаются на него по коду
        Map<String, Violation> rules = new LinkedHashMap<>();
        for (Violation violation : result.violations()) {
            rules.putIfAbsent(violation.ruleCode(), violation);
        }

        List<String> ruleItems = new ArrayList<>();
        for (Violation rule : rules.values()) {
            ruleItems.add(object(
                    6,
                    pair("id", string(rule.ruleCode())),
                    pair("name", string(rule.ruleName())),
                    pair("defaultConfiguration", "{ " + pair("level", string(levelOf(rule.errorLevel()))) + " }"),
                    pair(
                            "properties",
                            "{ " + pair("level", string(rule.errorLevel().name())) + ", "
                                    + pair("type", string(rule.errorType().name())) + " }")));
        }

        // Находка ссылается на правило по его позиции в списке; позиции собираются один раз
        Map<String, Integer> ruleIndexes = new HashMap<>();
        for (String ruleCode : rules.keySet()) {
            ruleIndexes.put(ruleCode, ruleIndexes.size());
        }
        List<String> resultItems = new ArrayList<>();
        for (Violation violation : result.violations()) {
            List<String> fields = new ArrayList<>(List.of(
                    pair("ruleId", string(violation.ruleCode())),
                    pair("ruleIndex", String.valueOf(ruleIndexes.get(violation.ruleCode()))),
                    pair("level", string(levelOf(violation.errorLevel()))),
                    pair("message", "{ " + pair("text", string(violation.message())) + " }")));
            List<String> properties = new ArrayList<>();
            if (showConfidence) {
                properties.add(pair("confidence", string(violation.confidenceOrDefault().name())));
                properties.add(pair("evidence", string(violation.evidence().kind().name())));
                properties.add(pair("framework", string(violation.evidence().context().framework().name())));
                properties.add(pair("coverage", string(violation.evidence().context().completeness().name())));
                if (violation.evidence().context().beforeCalibration() != null) {
                    properties.add(pair("confidenceBeforeCalibration",
                            string(violation.evidence().context().beforeCalibration().name())));
                }
                if (!violation.evidence().explanation().isEmpty()) {
                    properties.add(pair("confidenceReason", string(violation.evidence().explanation())));
                }
                if (violation.evidence().basis() != violation.evidence().kind()) {
                    properties.add(pair("originalEvidence", string(violation.evidence().basis().name())));
                }
            }
            if (!violation.evidence().relatedRules().isEmpty()) {
                properties.add(pair("relatedRuleIds", array(6, violation.evidence().relatedRules().stream()
                        .map(this::string).toList())));
            }
            if (!properties.isEmpty()) {
                fields.add(pair("properties", "{ " + String.join(", ", properties) + " }"));
            }
            if (!violation.evidence().origins().isEmpty()) {
                List<String> dependencies = violation.evidence().origins().stream()
                        .filter(origin -> origin.line() > 0)
                        .map(origin -> "{ " + physical(result.root(), origin.file(), origin.line(), origin.column()) + " }")
                        .distinct().toList();
                if (!dependencies.isEmpty()) {
                    fields.add(pair("relatedLocations", array(5, dependencies)));
                }
            }
            fields.add(pair("locations", "[ " + location(result.root(), violation) + " ]"));
            Detail detail = result.insights().details().get(violation);
            if (detail != null) {
                fields.add(pair("partialFingerprints", object(5, pair("zond/v1", string(detail.fingerprint())))));
                if (!detail.state().isEmpty()) {
                    fields.add(pair("baselineState", string(detail.state())));
                }
                String extra = detail.describe(showConfidence);
                if (!extra.isEmpty()) {
                    fields.set(3, pair("message", object(5, pair("text", string(violation.message() + extra)))));
                }
            }
            if (!violation.steps().isEmpty()) {
                fields.add(pair("codeFlows", codeFlows(result.root(), violation)));
            }
            resultItems.add(object(4, fields.toArray(String[]::new)));
        }

        String driver = object(
                4,
                pair("name", string(TOOL_NAME)),
                pair("version", string(ZondVersion.current())),
                pair("rules", array(5, ruleItems)));
        List<String> runFields = new ArrayList<>(List.of(
                pair("tool", "{\n" + INDENT.repeat(4) + pair("driver", driver) + "\n" + INDENT.repeat(3) + "}"),
                pair("results", array(3, resultItems))));
        if (result.insights().partial() || !result.insights().summary().isEmpty()) {
            runFields.add(pair(
                    "properties",
                    object(
                            3,
                            pair("partialAnalysis", Boolean.toString(result.insights().partial())),
                            pair(
                                    "analysis",
                                    array(
                                            4,
                                            result.insights().summary().stream()
                                                    .map(this::string)
                                                    .toList())),
                            pair(
                                    "absent",
                                    array(
                                            4,
                                            result.insights().absent().stream()
                                                    .map(this::string)
                                                    .toList())))));
        }
        String run = object(2, runFields.toArray(String[]::new));
        return object(
                        0,
                        pair("$schema", string(SCHEMA)),
                        pair("version", string(VERSION)),
                        pair("runs", "[\n" + INDENT.repeat(2) + run + "\n" + INDENT + "]"))
                + "\n";
    }

    private String codeFlows(Path root, Violation violation) {
        Map<Integer, List<String>> threads = new LinkedHashMap<>();
        for (Violation.Step step : violation.steps()) {
            String item = object(
                    9,
                    physical(root, step.file(), step.line()),
                    pair("message", "{ " + pair("text", string(step.action())) + " }"));
            threads.computeIfAbsent(step.task(), ignored -> new ArrayList<>()).add(object(8, pair("location", item)));
        }
        List<String> flows = new ArrayList<>();
        threads.forEach((id, locations) ->
                flows.add(object(7, pair("id", string(id.toString())), pair("locations", array(8, locations)))));
        return "[ " + object(5, pair("threadFlows", array(6, flows))) + " ]";
    }

    private String location(Path root, Violation violation) {
        return "{ " + physical(root, violation.file(), violation.line(), violation.evidence().column()) + " }";
    }

    private String physical(Path root, Path file, int line) {
        return physical(root, file, line, 0);
    }

    private String physical(Path root, Path file, int line, int column) {
        String artifact = "{ " + pair("uri", string(ReportFiles.relativize(root, file))) + ", "
                + pair("uriBaseId", string(SOURCE_ROOT)) + " }";
        // Строки в SARIF считаются с единицы; у находки на весь файл строки нет
        String offset = column > 0 ? ", " + pair("startColumn", String.valueOf(column)) : "";
        String region = line > 0
                ? ", " + pair("region", "{ " + pair("startLine", String.valueOf(line)) + offset + " }") : "";
        return pair("physicalLocation", "{ " + pair("artifactLocation", artifact) + region + " }");
    }

    private String levelOf(ErrorLevel level) {
        return switch (level) {
            case CRITICAL -> ERROR;
            case MAJOR -> WARNING;
            default -> NOTE;
        };
    }

    private String object(int depth, String... pairs) {
        String inner = INDENT.repeat(depth + 1);
        return "{\n" + inner + String.join(",\n" + inner, pairs) + "\n" + INDENT.repeat(depth) + "}";
    }

    private String array(int depth, List<String> items) {
        if (items.isEmpty()) {
            return "[]";
        }
        String inner = INDENT.repeat(depth + 1);
        return "[\n" + inner + String.join(",\n" + inner, items) + "\n" + INDENT.repeat(depth) + "]";
    }

    private String pair(String name, String value) {
        return string(name) + ": " + value;
    }

    // Строка JSON: кавычки, обратная косая черта и управляющие символы экранируются
    private String string(String value) {
        StringBuilder escaped = new StringBuilder("\"");
        for (int index = 0; index < value.length(); index++) {
            char symbol = value.charAt(index);
            switch (symbol) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (symbol < ' ') {
                        escaped.append(String.format("\\u%04x", (int) symbol));
                    } else {
                        escaped.append(symbol);
                    }
                }
            }
        }
        return escaped.append('"').toString();
    }
}
