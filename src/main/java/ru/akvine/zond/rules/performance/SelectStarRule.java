package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.StringLiterals;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;

@Component
public class SelectStarRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.SELECT_STAR_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет SQL-запросы с SELECT *";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return StringLiterals.findComplete(sourceFile.unit()).stream()
                .filter(literal -> selectsAll(literal.text()))
                .filter(literal -> !TestClasses.isInside(literal.node()))
                .map(literal -> violation(sourceFile, literal.node(),
                        "SELECT * выбирает все колонки. Проверьте, нужны ли они для маппинга."
                                + " При изменении схемы явная проекция помогает сохранить состав результата."))
                .toList();
    }

    private boolean selectsAll(String text) {
        if (text.indexOf('*') < 0) {
            return false;
        }
        SqlTokens tokens = SqlTokens.parse(text);
        int start = tokens.command();
        if (!tokens.is(start, "select") || !tokens.singleStatement()) {
            return false;
        }
        int first = start + 1;
        if (tokens.is(first, "distinct") || tokens.is(first, "all")) {
            first++;
        }
        int from = tokens.find(first, 0, "from");
        for (int i = first; i < from; i++) {
            if (tokens.depth(i) != 0 || !tokens.is(i, "*")) {
                continue;
            }
            if ((i == first || tokens.is(i - 1, ",") || tokens.is(i - 1, "."))
                    && (i + 1 == from || tokens.is(i + 1, ","))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
