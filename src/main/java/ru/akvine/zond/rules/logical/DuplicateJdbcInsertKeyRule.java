package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.sql.DuplicateInsertKeys;

@Component
public class DuplicateJdbcInsertKeyRule extends EnterpriseRule {
    public DuplicateJdbcInsertKeyRule() {
        super(RuleCodes.DUPLICATE_JDBC_INSERT_KEY_RULE_CODE,
                "Сверяет значения строк одного пакета INSERT с уникальными ключами из миграций",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DuplicateInsertKeys.inspect(scan);
    }
}
