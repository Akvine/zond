package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Kind;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Resource;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Utilization — отношение к сумме requests. При AverageValue масштабирование использует абсолютную величину. */
public final class AutoscalerChecks {
    private static final Map<String, String> SOURCES = Map.of("Resource", "resource", "ContainerResource",
            "containerResource", "External", "external", "Object", "object", "Pods", "pods");
    private static final Set<String> TYPES = Set.of("Value", "AverageValue", "Utilization");

    private AutoscalerChecks() {
    }

    public static void inspect(Resource resource, KubeTargets.Target target) {
        YamlNode spec = resource.spec();
        YamlNode min = spec.get("minReplicas");
        YamlNode max = spec.get("maxReplicas");
        List<YamlNode> metrics = spec.get("metrics").items();
        if (!KubeFields.dynamic(min) && !KubeFields.dynamic(max)) {
            long low = KubeFields.present(min) ? KubeFields.integer(min).orElse(-1) : 1;
            long high = KubeFields.integer(max).orElse(-1);
            boolean external = metrics.stream().anyMatch(m -> m.get("type").is("Object")
                    || m.get("type").is("External") || KubeFields.dynamic(m.get("type")));
            if (low < 0 || high < 1 || high > Integer.MAX_VALUE || high < low || low == 0 && !external) {
                resource.add(Kind.HPA, max.exists() ? max : spec, "maxReplicas должен быть положительным"
                        + " и не меньше minReplicas. Для нулевого минимума требуется метрика Object или External"
                        + " и поддержка масштабирования до нуля.");
            }
        }
        if (resource.root().get("apiVersion").text().equals("autoscaling/v2")) {
            for (YamlNode metric : metrics) {
                metric(resource, target, metric);
            }
        } else if (resource.root().get("apiVersion").text().equals("autoscaling/v1")) {
            YamlNode cpu = spec.get("targetCPUUtilizationPercentage");
            if (KubeFields.present(cpu) && !KubeFields.dynamic(cpu)) {
                if (KubeFields.integer(cpu).orElse(0) <= 0) {
                    resource.add(Kind.METRIC, cpu, "Целевая загрузка CPU должна быть положительным целым числом.");
                } else {
                    requests(resource, target, cpu, "cpu", "");
                }
            }
        }
    }

    private static void metric(Resource resource, KubeTargets.Target workload, YamlNode metric) {
        YamlNode type = metric.get("type");
        if (KubeFields.dynamic(type)) {
            return;
        }
        String key = SOURCES.get(type.text());
        if (key == null || !metric.get(key).isMap()
                || SOURCES.values().stream().filter(k -> KubeFields.present(metric.get(k))).count() != 1) {
            resource.add(Kind.METRIC, metric, "Метрика должна содержать один источник, соответствующий type.");
            return;
        }
        YamlNode source = metric.get(key);
        YamlNode target = source.get("target");
        YamlNode name = source.get("name");
        boolean container = key.equals("containerResource");
        boolean byResource = container || key.equals("resource");
        String id = source.get("container").text();
        if (KubeFields.dynamic(target.get("type")) || KubeFields.dynamic(name)
                || KubeFields.dynamic(source.get("container"))) {
            return;
        }
        if (container && !KubeWorkloads.validName(id) || byResource && name.text().isEmpty()
                || !validTarget(target, byResource, key.equals("pods"))) {
            resource.add(Kind.METRIC, source, "Проверьте источник метрики и тип target. Для Resource"
                    + " и ContainerResource задаётся одна положительная цель averageUtilization или averageValue.");
        } else if (byResource && target.get("type").text().equals("Utilization")) {
            requests(resource, workload, target, name.text(), container ? id : "");
        }
    }

    private static boolean validTarget(YamlNode target, boolean resource, boolean pods) {
        String type = target.get("type").text();
        if (!TYPES.contains(type) || pods && !type.equals("AverageValue") || resource && type.equals("Value")
                || !resource && type.equals("Utilization")) {
            return false;
        }
        String field = type.equals("Utilization") ? "averageUtilization"
                : type.equals("AverageValue") ? "averageValue" : "value";
        YamlNode value = target.get(field);
        if (!KubeFields.present(value) || List.of("value", "averageValue", "averageUtilization").stream()
                .filter(name -> KubeFields.present(target.get(name))).count() > 1) {
            return false;
        }
        if (KubeFields.dynamic(value)) {
            return true;
        }
        return type.equals("Utilization") ? KubeFields.integer(value).orElse(0) > 0
                : KubeQuantity.parse(value.text()).filter(q -> q.signum() > 0).isPresent();
    }

    private static void requests(Resource resource, KubeTargets.Target target, YamlNode metric, String key, String name) {
        if (target == null || !key.equals("cpu") && !key.equals("memory")) {
            return;
        }
        for (YamlNode container : target.running()) {
            if (!name.isEmpty() && !container.get("name").text().equals(name)) {
                continue;
            }
            YamlNode resources = container.get("resources");
            YamlNode request = resources.get("requests").get(key);
            YamlNode value = KubeFields.present(request) ? request : resources.get("limits").get(key);
            if (!KubeFields.dynamic(value) && KubeQuantity.parse(value.text()).filter(v -> v.signum() > 0).isEmpty()) {
                resource.add(Kind.UTILIZATION, metric, "Для расчёта Utilization нужен положительный запрос "
                        + key + ". В шаблоне у контейнера " + container.get("name").text()
                        + " его нет. Проверьте requests и значения, добавляемые LimitRange.");
                return;
            }
        }
    }
}
