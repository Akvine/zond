package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.text.CharacterTable;

@Component
public class CharacterTableIndexRule extends EnterpriseRule {
    public CharacterTableIndexRule() {
        super(RuleCodes.CHARACTER_TABLE_INDEX_RULE_CODE,
                "Индекс таблицы частот не ограничен допустимым алфавитом",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        CharacterTable.inspect(scan);
    }
}
