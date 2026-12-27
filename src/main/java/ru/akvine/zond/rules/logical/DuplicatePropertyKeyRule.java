package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.DuplicateKey;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.TextFiles;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class DuplicatePropertyKeyRule extends AbstractContextRule {
    @Override
    public String code() {
        return RuleCodes.DUPLICATE_PROPERTY_KEY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет повторы ключей в одном документе настроек .properties, .yml, .yaml и в файлах сообщений";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (TextFile file : context.textFiles()) {
            if (TextFiles.isMessages(file) || file.type() == TextFileType.SPRING_PROPERTIES
                    || file.type() == TextFileType.JUNIT_PROPERTIES) {
                Map<String, Integer> firstLines = new HashMap<>();
                for (TextFiles.Entry entry : TextFiles.properties(file.lines())) {
                    check(file.path(), entry.key(), entry.line(), firstLines, violations);
                }
            }
        }
        for (ConfigFile file : context.configFiles()) {
            for (DuplicateKey duplicate : file.duplicateKeys()) {
                violations.add(duplicate(file.path(), duplicate.key(), duplicate.firstLine(), duplicate.line()));
            }
            // Переопределение в следующем документе разрешено, карта первых строк для него своя.
            for (List<ConfigProperty> document : file.documents()) {
                Map<String, Integer> firstLines = new HashMap<>();
                for (ConfigProperty property : document) {
                    check(file.path(), property.key(), property.line(), firstLines, violations);
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private void check(Path file, String key, int line, Map<String, Integer> firstLines, List<Violation> violations) {
        Integer first = firstLines.putIfAbsent(key, line);
        if (first != null) {
            violations.add(duplicate(file, key, first, line));
        }
    }

    private Violation duplicate(Path file, String key, int firstLine, int line) {
        return violation(file, line, "Ключ '" + key + "' уже задан на строке " + firstLine
                + ". Оставьте одно определение в этом документе.");
    }
}
