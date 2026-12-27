package ru.akvine.zond.rules.codesmell;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.BuildFiles;
import ru.akvine.zond.rules.files.TextFiles;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class DuplicateDependencyRule extends AbstractContextRule {
    public record Key(String coordinates, BuildFiles.Variant variant, String configuration) {
    }

    @Override
    public String code() {
        return RuleCodes.DUPLICATE_DEPENDENCY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует pom.xml и build.gradle и ищет зависимости, объявленные дважды";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (TextFile file : context.textFiles()) {
            // Что и где объявлено в этом файле. В Gradle одна библиотека в разных конфигурациях
            // (implementation и annotationProcessor) - обычное дело, поэтому конфигурация входит в ключ
            Map<Key, BuildFiles.Dependency> declared = new HashMap<>();
            for (BuildFiles.Dependency dependency : BuildFiles.dependencies(file, context)) {
                if (dependency.managed() && TextFiles.isGradle(file)) {
                    continue;
                }
                Key key = new Key(dependency.coordinates(), dependency.variant(),
                        TextFiles.isGradle(file) ? dependency.scope() : dependency.managed() ? "management" : "direct");
                BuildFiles.Dependency first = declared.putIfAbsent(key, dependency);
                if (first != null) {
                    violations.add(violation(file.path(), dependency.line(),
                            "Зависимость " + dependency.coordinates() + " уже объявлена на строке " + first.line()
                                    + versions(first.version(), dependency.version())
                                    + ". Оставьте одно объявление")
                            .confirmedBySyntax("В одном файле сборки найдены два объявления зависимости."));
                }
            }
        }
        return violations;
    }

    private static String versions(String first, String second) {
        if (first.equals(second)) {
            return "";
        }
        if (first.isBlank() || second.isBlank() || first.contains("$") || second.contains("$")) {
            return ". Версии заданы по-разному. Сверьте итоговую версию с управляемыми зависимостями";
        }
        return ". Указаны разные версии '" + first + "' и '" + second + "'";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }
}
