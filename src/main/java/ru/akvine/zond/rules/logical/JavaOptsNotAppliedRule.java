package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.Deployments;
import ru.akvine.zond.rules.files.TextFiles;
import ru.akvine.zond.rules.support.deployment.ContainerDeployments;
import ru.akvine.zond.rules.support.deployment.ContainerPlan;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code JAVA_OPTS} - не переменная JVM, а договоренность: ее подставляет в команду запуска сценарий
 * ({@code catalina.sh}, сценарий базового образа) либо сама команда: {@code java $JAVA_OPTS -jar app.jar}. Если
 * образ запускает {@code java -jar app.jar} напрямую, переменная никем не читается: размер кучи, прокси,
 * кодировка и остальные параметры, заданные в манифесте, до JVM не доходят - и никакой ошибки при этом нет.
 * Сама JVM читает {@code JAVA_TOOL_OPTIONS} (и {@code JDK_JAVA_OPTIONS} с Java 9).
 */
@Component
public class JavaOptsNotAppliedRule extends AbstractContextRule {
    private static final String JAVA_OPTS = "JAVA_OPTS";
    // java_opts: ..., javaOpts: ... в values-файле Helm: шаблон превращает ключ в переменную окружения
    private static final Pattern HELM_DEFINITION = Pattern.compile("(?i)^\\s*(java_?opts)\\s*:.*");
    private static final Pattern ENV_NAME = Pattern.compile("^\\s*(-\\s*)?name:\\s*[\"']?" + JAVA_OPTS + "[\"']?\\s*$");

    @Override
    public String code() {
        return RuleCodes.JAVA_OPTS_NOT_APPLIED_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует Dockerfile, docker-compose, манифесты Kubernetes и values-файлы Helm и ищет переменную"
                + " JAVA_OPTS, которую команда запуска образа не подставляет: параметры JVM из нее не применяются";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        ContainerDeployments plans = ContainerDeployments.of(context);
        for (ContainerPlan plan : plans.unusedOptions()) {
            int line = plan.java().process().environment().get(JAVA_OPTS).line();
            String prefix = plan.inferred() ? "Проверьте фактическую команду образа. " : "";
            Violation finding = violation(plan.optionsFile().path(), line, prefix + plan.optionsMessage());
            violations.add(plan.inferred() ? finding.withConfidence(Confidence.SUSPICION) : finding);
        }
        List<ContainerPlan> images = plans.images();
        if (images.size() == 1 && images.getFirst().java().application()
                && !images.getFirst().java().process().optionsUsed()) {
            checkCharts(context, images.getFirst(), violations);
        }
        return violations;
    }

    private void checkCharts(ScanContext context, ContainerPlan image, List<Violation> violations) {
        List<TextFile> deployments = context.textFiles().stream().filter(Deployments::isDeployment).toList();
        for (TextFile file : deployments) {
            if (!TextFiles.isHelmValues(file)) {
                continue;
            }
            for (Deployments.Line line : Deployments.lines(file)) {
                Matcher key = HELM_DEFINITION.matcher(line.text());
                if (key.matches() && becomesVariable(key.group(1), deployments)) {
                    violations.add(violation(file.path(), line.number(),
                            "Проверьте, как чарт передаёт параметры JVM. " + image.optionsMessage())
                            .withConfidence(Confidence.SUSPICION));
                }
            }
        }
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    /**
     * @return true, если ключ values шаблоны превращают в переменную окружения, а не вставляют в команду: ключ в
     * шаблонах не назван вовсе (переменные собираются циклом по разделу env) либо стоит значением JAVA_OPTS
     */
    private boolean becomesVariable(String key, List<TextFile> deployments) {
        Pattern mention = Pattern.compile("\\.Values\\.[\\w.]*\\b" + Pattern.quote(key) + "\\b");
        for (TextFile file : deployments) {
            if (!TextFiles.isKubernetes(file)) {
                continue;
            }
            List<Deployments.Line> lines = Deployments.lines(file);
            for (int index = 0; index < lines.size(); index++) {
                if (mention.matcher(lines.get(index).text()).find()
                        && (index == 0 || !ENV_NAME.matcher(lines.get(index - 1).text()).matches())) {
                    return false;
                }
            }
        }
        return true;
    }
}
