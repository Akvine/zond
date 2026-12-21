package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.Dockerfiles;
import ru.akvine.zond.rules.files.TextFiles;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Component
public class DockerRootUserRule extends AbstractContextRule {
    private static final Pattern ROOT = Pattern.compile("(?:root|0+)(?::.*)?");

    @Override
    public String code() {
        return RuleCodes.DOCKER_ROOT_USER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует Dockerfile и ищет образы, в которых приложение запускается от root";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (TextFile file : context.textFiles()) {
            if (!TextFiles.isDockerfile(file)) {
                continue;
            }
            List<Dockerfiles.Stage> stages = Dockerfiles.stages(file);
            if (stages.isEmpty()) {
                continue;
            }
            Dockerfiles.Stage stage = stages.getLast();
            Dockerfiles.Instruction user = stage.user().orElse(null);
            if (user == null || user.arguments().contains("$")) {
                String reason = user == null
                        ? "Пользователь не задан явно и зависит от базового образа."
                        : "Пользователь задан через переменную сборки.";
                violations.add(violation(file.path(), user == null ? stage.line() : user.line(),
                        reason + " Проверьте, что при запуске используется непривилегированная учётная запись.")
                        .withConfidence(Confidence.SUSPICION));
            } else if (ROOT.matcher(user.arguments()).matches()) {
                violations.add(violation(file.path(), user.line(),
                        "Последняя действующая инструкция USER задаёт root. Проверьте, можно ли использовать"
                                + " непривилегированного пользователя в итоговом образе.")
                        .confirmedBySyntax("В Dockerfile явно указан root или UID 0."));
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
