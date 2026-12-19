package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SqlTokens;

@Component
public class MyBatisUnrestrictedChangeRule extends EnterpriseRule {
    public MyBatisUnrestrictedChangeRule() {
        super(RuleCodes.MYBATIS_UNRESTRICTED_CHANGE_RULE_CODE,
                "UPDATE или DELETE в MyBatis может затронуть все строки при пустом фильтре",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        for (SqlSources.Query query : SqlSources.of(scan.context())) {
            if (query.node().isPresent()) {
                continue;
            }
            SqlTokens sql = SqlTokens.parse(query.text());
            if (!sql.unrestrictedChange()) {
                continue;
            }
            boolean update = sql.is(sql.command(), "update");
            if (update && sql.find(sql.command() + 1, 0, "set") < 0) {
                continue;
            }
            String command = update ? "UPDATE" : "DELETE";
            scan.report(query.file(), query.line(), "В MyBatis возможен " + command
                    + " без ограничивающего WHERE. Проверьте ветку с пустым фильтром и задайте обязательное условие");
        }
    }
}
