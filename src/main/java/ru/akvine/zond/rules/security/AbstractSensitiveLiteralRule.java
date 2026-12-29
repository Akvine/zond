package ru.akvine.zond.rules.security;

import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.SensitiveResourceRule;
import ru.akvine.zond.rules.support.privacy.PrivateDataIndex;
import ru.akvine.zond.rules.support.privacy.SensitiveFindings;
import ru.akvine.zond.rules.support.privacy.SensitiveFindings.Finding;
import ru.akvine.zond.rules.support.privacy.SensitiveFindings.Group;

import java.util.ArrayList;
import java.util.List;

public abstract class AbstractSensitiveLiteralRule extends AbstractContextRule implements SensitiveResourceRule {
    private static final RuleParameter INCLUDE_EXAMPLES = new RuleParameter("include-examples", 1,
            "Сообщать о совпадениях в примерах и тестовых данных с низкой уверенностью");
    private static final RuleParameter INCLUDE_SERVICE = new RuleParameter("include-service-addresses", 1,
            "Сообщать о служебных адресах вроде support и noreply с низкой уверенностью");
    private final String code;
    private final Group group;
    private final ErrorLevel level;
    private final String description;
    private final String action;

    protected AbstractSensitiveLiteralRule(String code, Group group, ErrorLevel level, String description, String action) {
        this.code = code;
        this.group = group;
        this.level = level;
        this.description = description;
        this.action = action;
    }

    @Override
    public String code() {
        return code;
    }

    @Override
    public String description() {
        return description;
    }

    @Override
    public ErrorLevel errorLevel() {
        return level;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    @Override
    public List<RuleParameter> parameters() {
        return group == Group.EMAIL ? List.of(INCLUDE_EXAMPLES, INCLUDE_SERVICE) : List.of(INCLUDE_EXAMPLES);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        boolean examples = value(INCLUDE_EXAMPLES) > 0;
        boolean service = group != Group.EMAIL || value(INCLUDE_SERVICE) > 0;
        List<Violation> result = new ArrayList<>();
        List<Finding> findings = PrivateDataIndex.of(context).findings();
        for (Finding finding : SensitiveFindings.select(findings, group, examples, service)) {
            String prefix = finding.example() ? "В примере или тестовых данных обнаружен признак" : "Возможная утечка";
            String detail = finding.additional() == 0 ? "" : " Достигнут лимит строк этой группы в файле. "
                    + "Дополнительных совпадений " + finding.additional() + ".";
            String message = prefix + " — " + finding.label() + ". " + action + detail;
            result.add(violation(finding.file(), finding.line(), message).withConfidence(finding.confidence()));
        }
        return result;
    }
}
