package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.JavaVersions;
import ru.akvine.zond.rules.support.deployment.DockerBuild;
import ru.akvine.zond.rules.support.deployment.JavaRuntimeImage;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

/**
 * Образ для запуска несет Java старше той, под которую собирают проект: {@code FROM openjdk:11} при
 * {@code java.version} 21. JVM не загружает классы более новой версии - контейнер падает при запуске с
 * UnsupportedClassVersionError, и видно это только после сборки образа
 */
@Component
public class DockerJavaOlderThanBuildRule extends AbstractContextRule {
    @Override
    public String code() {
        return RuleCodes.DOCKER_JAVA_OLDER_THAN_BUILD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сверяет Dockerfile с файлами сборки и ищет образ с Java старше той, под которую собирают проект";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (DockerBuild build : DockerBuild.of(context).values()) {
            DockerBuild.Image image = build.target("");
            if (image == null || image.base().contains("$")) {
                continue;
            }
            OptionalInt built = JavaVersions.of(context).deployment(build.file().path());
            OptionalInt provided = JavaRuntimeImage.version(image.base());
            if (built.isPresent() && provided.isPresent() && provided.getAsInt() < built.getAsInt()) {
                String prefix = image.variable() ? "При значениях ARG по умолчанию " : "";
                Violation finding = violation(build.file().path(), image.baseLine(), prefix
                        + "образ содержит Java " + provided.getAsInt() + ", а проект собирают под Java "
                        + built.getAsInt() + ". Для запуска без UnsupportedClassVersionError"
                        + " проверьте целевую версию классов и версию JVM в итоговом образе.");
                violations.add(image.variable() ? finding.withConfidence(Confidence.SUSPICION) : finding);
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
