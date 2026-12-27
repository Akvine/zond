package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.deployment.ContainerDeployments;
import ru.akvine.zond.rules.support.deployment.ContainerPlan;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code ENTRYPOINT java -jar app.jar} - запись без квадратных скобок. Docker выполняет такую команду как
 * {@code /bin/sh -c "java -jar app.jar"}: первым процессом контейнера становится оболочка, а JVM - ее потомком.
 * Сигнал остановки получает первый процесс, и до JVM он может не дойти: приложение не завершит запросы и не
 * закроет соединения, а по истечении отведенного времени контейнер убьют.
 */
@Component
public class DockerShellFormEntrypointRule extends AbstractContextRule {
    @Override
    public String code() {
        return RuleCodes.DOCKER_SHELL_FORM_ENTRYPOINT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует Dockerfile и ищет запуск JVM через оболочку без exec: первым процессом"
                + " контейнера становится оболочка, и сигнал остановки до приложения может не дойти";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (ContainerPlan plan : ContainerDeployments.of(context).images()) {
            if (plan.java().signalRisk()) {
                violations.add(violation(plan.source().path(), plan.java().command().line(),
                        "Команда " + plan.origin() + " запускает JVM через оболочку, например /bin/sh -c,"
                        + " без exec. Сигнал SIGTERM может не дойти до Java. Передайте массив аргументов"
                        + " или замените оболочку через exec java."));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.RESOURCE;
    }
}
