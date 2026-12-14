package ru.akvine.zond.rules.datetime;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CapacityFacts;
import ru.akvine.zond.rules.support.Review;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class DatabaseTimezoneMismatchRule extends EnterpriseRule {
    public DatabaseTimezoneMismatchRule() {
        super(RuleCodes.DATABASE_TIMEZONE_MISMATCH_RULE_CODE,
                "Часовые пояса JDBC и Hibernate используют разные правила смещения",
                ErrorLevel.MAJOR, ErrorType.DATE_AND_TIME, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        Pattern zone = Pattern.compile("(?i)[?&](?:serverTimezone|connectionTimeZone)=([^&;]+)");
        for (ConfigFile file : CapacityFacts.production(scan)) {
            file.find("spring.jpa.properties.hibernate.jdbc.time_zone")
                    .ifPresent(
                            jpa ->
                                    file.find("spring.datasource.url")
                                            .ifPresent(
                                                    jdbc -> {
                                                        Matcher match = zone.matcher(jdbc.value());
                                                        if (match.find()
                                                                && CapacityFacts.mismatch(
                                                                        jpa.value(),
                                                                        match.group(1))) {
                                                            scan.report(
                                                                    file.path(),
                                                                    jpa.line(),
                                                                    "Сверьте преобразование времени Hibernate и драйвером для одной БД");
                                                        }
                                                    }));
        }
    }
}
