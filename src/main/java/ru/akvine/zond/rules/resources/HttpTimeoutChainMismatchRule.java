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

import java.util.Locale;
import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class HttpTimeoutChainMismatchRule extends EnterpriseRule {
    private static final Pattern TIMEOUT =
            Pattern.compile("spring\\.cloud\\.openfeign\\.client\\.config\\.[^.]+\\.readtimeout|spring\\.http\\.client\\.readtimeout");

    public HttpTimeoutChainMismatchRule() {
        super(RuleCodes.HTTP_TIMEOUT_CHAIN_MISMATCH_RULE_CODE,
                "Таймаут входящего запроса меньше ожидания ответа зависимого HTTP-сервиса",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        for (ConfigFile file : CapacityFacts.production(scan)) {
            long budget = CapacityFacts.duration(file, "spring.mvc.async.request-timeout");
            if (budget <= 0) {
                continue;
            }
            for (ConfigProperty p : file.properties()) {
                String key = p.key().replace("-", "").toLowerCase(Locale.ROOT);
                if (!TIMEOUT.matcher(key).matches()) {
                    continue;
                }
                long read = millis(p.value());
                if (read > budget) {
                    scan.report(
                            file.path(),
                            p.line(),
                            "MVC допускает "
                                    + budget
                                    + " мс, клиент "
                                    + read
                                    + " мс. Сверьте путь запроса и политику отмены");
                }
            }
        }
    }
}
