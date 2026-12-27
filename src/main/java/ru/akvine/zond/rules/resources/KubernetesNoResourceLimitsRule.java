package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.files.TextFiles;

import java.util.ArrayList;
import java.util.List;

@Component
public class KubernetesNoResourceLimitsRule extends AbstractContextRule {
    private static final String RESOURCES = "resources";
    private static final String REQUESTS = "requests";
    private static final String LIMITS = "limits";
    private static final String NAME = "name";

    @Override
    public String code() {
        return RuleCodes.KUBERNETES_NO_RESOURCE_LIMITS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует манифесты Kubernetes и ищет контейнеры без лимитов CPU и памяти";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (TextFile file : context.textFiles()) {
            if (!TextFiles.isKubernetes(file)) {
                continue;
            }
            for (Kubernetes.Workload workload : Kubernetes.of(context).workloads(file)) {
                for (YamlNode container : workload.containers()) {
                    YamlNode budget = workload.podSpec().get(RESOURCES);
                    YamlNode resources = container.get(RESOURCES);
                    if (declared(resources.get(LIMITS)) || declared(budget.get(LIMITS))) {
                        // При отсутствии явного запроса Kubernetes обычно копирует соответствующий лимит.
                        continue;
                    }
                    boolean hasRequests = declared(resources.get(REQUESTS)) || declared(budget.get(REQUESTS));
                    String missing = hasRequests ? "лимиты" : "запросы и лимиты";
                    violations.add(violation(file.path(), container.line(),
                            "У контейнера '" + container.get(NAME).text() + "' (" + workload.kind() + " "
                                    + workload.name() + ") в манифесте не заданы " + missing
                                    + " CPU и памяти. Проверьте resources и значения по умолчанию в LimitRange"));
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
        return ErrorType.RESOURCE;
    }

    private boolean declared(YamlNode resources) {
        return specified(resources.get("cpu")) || specified(resources.get("memory"));
    }

    private boolean specified(YamlNode resource) {
        return resource.exists() && resource.scalarType() != YamlNode.ScalarType.NULL;
    }
}
