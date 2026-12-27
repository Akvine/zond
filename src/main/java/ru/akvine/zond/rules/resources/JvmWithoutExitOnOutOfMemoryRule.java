package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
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
 * {@code ENTRYPOINT ["java", "-jar", "/app.jar"]}: если приложению не хватит памяти, OutOfMemoryError получит тот
 * поток, которому не повезло, - в том числе служебный поток веб-сервера, принимающий соединения. Процесс при этом
 * остается жив: контейнер считается работающим, но на запросы уже не отвечает, и перезапускать его некому. С флагом
 * -XX:+ExitOnOutOfMemoryError JVM завершается при первой же нехватке памяти, и контейнер поднимают заново.
 */
@Component
public class JvmWithoutExitOnOutOfMemoryRule extends AbstractContextRule {
    @Override
    public String code() {
        return RuleCodes.JVM_WITHOUT_EXIT_ON_OUT_OF_MEMORY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует Dockerfile, docker-compose и манифесты Kubernetes и ищет запуск JVM без флага"
                + " -XX:+ExitOnOutOfMemoryError: после нехватки памяти процесс остается жив, но перестает отвечать";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (ContainerPlan plan : ContainerDeployments.of(context).missingExit()) {
            Violation finding = violation(plan.source().path(), plan.java().command().line(),
                    "В параметрах JVM не найден -XX:+ExitOnOutOfMemoryError. После нехватки памяти"
                    + " процесс может остаться жив, но перестать отвечать. Проверьте политику перезапуска"
                    + " и возможность добавить флаг в команду запуска или JAVA_TOOL_OPTIONS.");
            violations.add(plan.missingExitUncertain() ? finding.withConfidence(Confidence.SUSPICION) : finding);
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
