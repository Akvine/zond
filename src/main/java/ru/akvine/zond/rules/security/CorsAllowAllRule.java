package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.web.CorsPolicies;

import java.util.ArrayList;
import java.util.List;

@Component
public class CorsAllowAllRule extends AbstractContextRule {
    @Override
    public String code() {
        return RuleCodes.CORS_ALLOW_ALL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет CORS, открытый для любых сайтов";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return checkSources(List.of(sourceFile));
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        return checkSources(context.sources());
    }

    private List<Violation> checkSources(List<SourceFile> sources) {
        CorsPolicies policies = CorsPolicies.of(sources);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sources) {
            for (CorsPolicies.Finding finding : policies.forFile(source)) {
                if (!finding.invalid()) {
                    Confidence confidence = finding.credentials() ? Confidence.CONFIRMED : Confidence.SUSPICION;
                    violations.add(violation(source, finding.node(), finding.detail()).withConfidence(confidence));
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }
}
