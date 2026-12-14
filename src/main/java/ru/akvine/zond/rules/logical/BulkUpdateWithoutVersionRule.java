package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.PersistenceFacts;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Review;

import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class BulkUpdateWithoutVersionRule extends EnterpriseRule {
    public BulkUpdateWithoutVersionRule() {
        super(RuleCodes.BULK_UPDATE_WITHOUT_VERSION_RULE_CODE,
                "Массовый UPDATE версионируемой сущности обходит поле версии",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods()
                .filter(m -> Annotations.has(m, "Modifying"))
                .forEach(
                        m -> {
                            String query =
                                    Queries.find(m)
                                            .filter(q -> !Queries.isNative(q))
                                            .flatMap(Queries::text)
                                            .orElse("");
                            PersistenceFacts.entity(scan, m)
                                    .filter(
                                            e ->
                                                    query.matches(
                                                            "(?is)\\s*update\\s+"
                                                                    + Pattern.quote(
                                                                            e.getNameAsString())
                                                                    + "\\s+.*"))
                                    .ifPresent(
                                            e ->
                                                    e.getFields().stream()
                                                            .filter(
                                                                    f ->
                                                                            Annotations.has(
                                                                                    f, "Version"))
                                                            .forEach(
                                                                    f -> {
                                                                        String version =
                                                                                f.getVariable(0)
                                                                                        .getNameAsString();
                                                                        if (!Pattern.compile(
                                                                                        "(?i)\\b"
                                                                                                + Pattern
                                                                                                        .quote(
                                                                                                                version)
                                                                                                + "\\b")
                                                                                .matcher(query)
                                                                                .find()) {
                                                                            scan.report(
                                                                                    m,
                                                                                    "Проверьте условие и обновление поля "
                                                                                            + version);
                                                                        }
                                                                    }));
                        });
    }
}
