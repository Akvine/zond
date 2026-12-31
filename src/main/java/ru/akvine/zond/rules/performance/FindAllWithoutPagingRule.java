package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.QueryAnalysis;
import ru.akvine.zond.rules.support.QueryAnalysis.Selection;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Component
public class FindAllWithoutPagingRule extends AbstractRule {
    private static final Pattern DICTIONARY = Pattern.compile(
            ".*(type|status|role|authority|permission|country|currency|language|locale|setting|config|configuration"
                    + "|dictionary|category|kind|unit)s?(repository|repo|dao|mapper)", Pattern.CASE_INSENSITIVE);

    @Override
    public String code() {
        return RuleCodes.FIND_ALL_WITHOUT_PAGING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет findAll без ограничения числа загруженных записей";
    }

    @Override
    public List<Violation> check(SourceFile source) {
        List<Violation> findings = new ArrayList<>();
        for (Selection selection : QueryAnalysis.of(source).selections()) {
            if (!selection.findAll()) {
                continue;
            }
            String sorting = selection.call().getArguments().isEmpty() ? ""
                    : " Один порядок выдачи не задаёт размер страницы.";
            String message = switch (selection.read().source()) {
                case FILE -> "Метод findAll читает файл в память целиком."
                        + " На больших файлах рассмотрите построчную обработку или чтение блоками.";
                case COLLECTED_STREAM -> "Результат findAll накапливается в памяти без ограничения размера."
                        + " Рассмотрите обработку по частям или ограничение до сбора потока.";
                case DIRECT, DATABASE -> "Метод findAll загружает записи без ограничения размера выборки."
                        + sorting
                        + " Для больших объёмов рассмотрите Pageable, фильтр или потоковую обработку.";
            };
            Violation risk = violation(source, selection.call().getName(), message);
            if (selection.call().getScope().map(MethodCalls::receiverName)
                    .filter(name -> DICTIONARY.matcher(name).matches()).isPresent()) {
                risk = risk.withConfidence(Confidence.SUSPICION);
            }
            findings.add(selection.describe(risk, selection.call().getName(), explainPaths()));
        }
        return findings;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
