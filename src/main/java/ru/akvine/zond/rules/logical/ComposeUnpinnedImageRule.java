package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.ComposeFiles;
import ru.akvine.zond.rules.files.Images;

import java.util.ArrayList;
import java.util.List;

@Component
public class ComposeUnpinnedImageRule extends AbstractContextRule {
    private static final String IMAGE = "image";

    @Override
    public String code() {
        return RuleCodes.COMPOSE_UNPINNED_IMAGE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует docker-compose и ищет образы сервисов без тега или с тегом latest";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (TextFile file : context.textFiles()) {
            ComposeFiles.services(file, context).forEach((name, service) -> {
                YamlNode image = service.get(IMAGE);
                boolean build = service.get("build").exists();
                YamlNode policy = service.get("pull_policy");
                if (build && (policy.is("build") || policy.is("never"))) {
                    return;
                }
                if (build && Images.isUnpinned(image.text()) && !policy.is("always")) {
                    violations.add(violation(file.path(), image.line(),
                            "Имя образа сервиса '" + name + "' используется и для локальной сборки."
                                    + " Если образ загружается из реестра, проверьте тег и политику загрузки.")
                            .withConfidence(Confidence.SUSPICION).withLevel(ErrorLevel.INFO));
                } else if (Images.isUnpinned(image.text())) {
                    violations.add(violation(file.path(), image.line(),
                            "Сервис '" + name + "' использует образ '" + image.text() + "' без точной версии."
                                    + " после очередного docker compose pull под тем же именем придет другой образ;"
                                    + " укажите конкретный тег"));
                }
            });
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
