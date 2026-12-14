package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CapacityFacts;
import ru.akvine.zond.rules.support.Review;

import java.util.List;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class DatabaseConnectionBudgetExceededRule extends EnterpriseRule {
    public DatabaseConnectionBudgetExceededRule() {
        super(RuleCodes.DATABASE_CONNECTION_BUDGET_EXCEEDED_RULE_CODE,
                "Лимит соединений базы меньше суммарного размера пулов реплик",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        long replicas = CapacityFacts.replicas(scan);
        if (replicas < 1) {
            return;
        }
        for (ConfigFile file : CapacityFacts.production(scan)) {
            long limit = file.find("database.max-connections").map(p -> positive(p.value())).orElse((long) value(LIMIT));
            if (limit <= 0) {
                continue;
            }
            file.find("spring.datasource.hikari.maximum-pool-size")
                    .ifPresent(
                            pool -> {
                                long size = positive(pool.value());
                                if (size > limit / replicas) {
                                    scan.report(
                                            file.path(),
                                            pool.line(),
                                            "Число реплик — "
                                                    + replicas
                                                    + ", размер пула — "
                                                    + size
                                                    + ", лимит соединений — "
                                                    + limit
                                                    + ". Сверьте бюджет с другими клиентами БД");
                                }
                            });
        }
    }

    private static final RuleParameter LIMIT = new RuleParameter("connection-budget", 0,
            "Доступно соединений для приложения. Ноль означает неизвестный лимит");
    @Override public List<RuleParameter> parameters() { return List.of(LIMIT); }
}
