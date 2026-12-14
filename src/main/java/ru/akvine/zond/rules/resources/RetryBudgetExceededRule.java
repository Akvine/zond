package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CapacityFacts;
import ru.akvine.zond.rules.support.Review;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class RetryBudgetExceededRule extends EnterpriseRule {
    public RetryBudgetExceededRule() {
        super(RuleCodes.RETRY_BUDGET_EXCEEDED_RULE_CODE,
                "Паузы между попытками превышают общий таймаут операции",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        for (ConfigFile file : CapacityFacts.production(scan)) {
            for (ConfigProperty p : file.properties()) {
                Matcher matcher = Pattern.compile("resilience4j\\.retry\\.instances\\.([^.]+)\\.max-?attempts",
                        Pattern.CASE_INSENSITIVE).matcher(p.key());
                if (!matcher.matches()) {
                    continue;
                }
                String name = matcher.group(1);
                String prefix = "resilience4j.retry.instances." + name;
                long attempts = positive(p.value());
                long delay = CapacityFacts.duration(file, prefix + ".wait-duration");
                long timeout = CapacityFacts.duration(file, "resilience4j.timelimiter.instances." + name + ".timeout-duration");
                if (delay > 0 && timeout > 0 && attempts > 1 && attempts - 1 > timeout / delay) {
                    scan.report(
                            file.path(),
                            p.line(),
                            "Задержка повторов для "
                                    + name
                                    + " — "
                                    + (attempts - 1)
                                    + " × "
                                    + delay
                                    + " мс. Проверьте, охватывает ли таймаут "
                                    + timeout
                                    + " мс все попытки");
                }
            }
        }
    }
}
