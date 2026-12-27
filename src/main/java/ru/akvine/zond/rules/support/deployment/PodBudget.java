package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Kind;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Resource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/** Ресурсы pod-level при включённом PodLevelResources. Сравниваем только явно заданные границы пода. */
public final class PodBudget {
    private PodBudget() {
    }

    public static void inspect(Resource resource, Kubernetes.Workload workload) {
        YamlNode resources = workload.podSpec().get("resources");
        if (!resources.isMap()) {
            return;
        }
        for (String key : List.of("cpu", "memory")) {
            YamlNode request = resources.get("requests").get(key);
            amount(request).ifPresent(value -> {
                BigDecimal total = aggregate(workload, key);
                if (total.compareTo(value) > 0) {
                    resource.add(Kind.REQUEST, request, "Запрос " + key + " на уровне пода меньше"
                            + " совокупного запроса контейнеров. Проверьте сумму запросов и пик инициализации"
                            + " с учётом уже запущенных sidecar.");
                }
            });
            amount(resources.get("limits").get(key)).ifPresent(limit -> {
                for (YamlNode container : workload.containers()) {
                    YamlNode field = container.get("resources").get("limits").get(key);
                    if (amount(field).filter(value -> value.compareTo(limit) > 0).isPresent()) {
                        resource.add(Kind.LIMIT, field, "Лимит " + key + " контейнера больше лимита всего пода.");
                    }
                }
            });
        }
    }

    private static BigDecimal aggregate(Kubernetes.Workload workload, String key) {
        BigDecimal steady = BigDecimal.ZERO;
        for (YamlNode application : workload.containers()) {
            steady = steady.add(request(application, key));
        }
        BigDecimal sidecars = BigDecimal.ZERO;
        BigDecimal peak = BigDecimal.ZERO;
        for (YamlNode init : workload.podSpec().get("initContainers").items()) {
            BigDecimal required = sidecars.add(request(init, key));
            peak = peak.max(required);
            if (init.get("restartPolicy").text().equals("Always")) {
                sidecars = required;
            }
        }
        return steady.add(sidecars).max(peak);
    }

    private static BigDecimal request(YamlNode container, String key) {
        YamlNode resources = container.get("resources");
        YamlNode requested = resources.get("requests").get(key);
        YamlNode configured = KubeFields.present(requested) ? requested : resources.get("limits").get(key);
        return amount(configured).orElse(BigDecimal.ZERO);
    }

    private static Optional<BigDecimal> amount(YamlNode field) {
        return KubeQuantity.parse(field.text()).filter(value -> value.signum() >= 0);
    }
}
