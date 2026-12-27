package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Kind;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Resource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Стратегия обновления зависит от вида контроллера. Лимит потерь и добавочных подов имеет разные ограничения. */
public final class RolloutChecks {
    private static final Set<String> SET_OPERATORS = Set.of("In", "NotIn");
    private static final Set<String> UNARY_OPERATORS = Set.of("Exists", "DoesNotExist");
    private static final Pattern PERCENT = Pattern.compile("(\\d{1,10})%");

    private RolloutChecks() {
    }

    public static void inspect(Resource resource, Kubernetes.Workload workload) {
        YamlNode spec = resource.spec();
        YamlNode labels = workload.template().get("metadata").get("labels");
        if (resource.root().get("apiVersion").text().equals("apps/v1")) {
            selector(resource, spec.get("selector"), labels);
        }
        for (String field : List.of("replicas", "minReadySeconds", "revisionHistoryLimit")) {
            if (field.equals("replicas") && resource.kind().equals("DaemonSet")
                    || field.equals("revisionHistoryLimit") && resource.kind().equals("ReplicaSet")) {
                continue;
            }
            YamlNode value = spec.get(field);
            if (KubeFields.present(value) && !KubeFields.dynamic(value) && !nonNegativeInt(value)) {
                resource.add(Kind.REPLICAS, value, field + " должно быть неотрицательным целым числом.");
            }
        }
        if (resource.kind().equals("Deployment")) {
            progress(resource);
        }
        if (!resource.kind().equals("ReplicaSet")) {
            strategy(resource);
        }
    }

    private static void selector(Resource resource, YamlNode selector, YamlNode labels) {
        if (!selector.isMap()) {
            return;
        }
        Map<String, YamlNode> terms = selector.get("matchLabels").entries();
        List<YamlNode> expressions = selector.get("matchExpressions").items();
        boolean empty = terms.isEmpty() && expressions.isEmpty();
        boolean mismatch = false;
        for (Map.Entry<String, YamlNode> item : terms.entrySet()) {
            YamlNode actual = labels.get(item.getKey());
            if (!KubeFields.dynamic(item.getValue()) && !KubeFields.dynamic(actual)
                    && (!actual.exists() || !item.getValue().text().equals(actual.text()))) {
                mismatch = true;
            }
        }
        for (YamlNode expression : expressions) {
            String key = expression.get("key").text();
            YamlNode operator = expression.get("operator");
            List<YamlNode> values = expression.get("values").items();
            if (KubeFields.dynamic(operator) || KubeFields.dynamic(expression.get("key"))
                    || values.stream().anyMatch(KubeFields::dynamic)) {
                continue;
            }
            boolean valid = SET_OPERATORS.contains(operator.text()) && !values.isEmpty()
                    || UNARY_OPERATORS.contains(operator.text()) && values.isEmpty();
            if (!valid || key.isBlank()) {
                resource.add(Kind.EXPRESSION, expression, "В matchExpressions задайте key и оператор."
                        + " In и NotIn требуют values, Exists и DoesNotExist работают без значений.");
                return;
            }
            YamlNode value = labels.get(key);
            if (!KubeFields.dynamic(value) && !matches(operator.text(), values, value)) {
                mismatch = true;
            }
        }
        if (empty || mismatch) {
            resource.add(Kind.SELECTOR, selector, empty ? "Селектор контроллера не должен быть пустым."
                    : "Селектор контроллера не соответствует меткам spec.template.metadata.labels.");
        }
    }

    private static boolean matches(String operator, List<YamlNode> values, YamlNode actual) {
        boolean member = actual.exists() && values.stream().anyMatch(v -> v.text().equals(actual.text()));
        return switch (operator) {
            case "In" -> member;
            case "NotIn" -> !member;
            case "Exists" -> actual.exists();
            case "DoesNotExist" -> !actual.exists();
            default -> false;
        };
    }

    private static void progress(Resource resource) {
        YamlNode deadline = resource.spec().get("progressDeadlineSeconds");
        YamlNode ready = resource.spec().get("minReadySeconds");
        if (KubeFields.dynamic(deadline) || KubeFields.dynamic(ready)) {
            return;
        }
        long wait = KubeFields.integer(ready).orElse(0);
        long limit = KubeFields.present(deadline) ? KubeFields.integer(deadline).orElse(-1) : 600;
        if (limit <= wait || limit > Integer.MAX_VALUE) {
            resource.add(Kind.PROGRESS, deadline.exists() ? deadline : ready,
                    "progressDeadlineSeconds должен быть больше minReadySeconds."
                    + " Срок прогресса по умолчанию составляет 600 секунд.");
        }
    }

    private static void strategy(Resource resource) {
        boolean deployment = resource.kind().equals("Deployment");
        boolean daemon = resource.kind().equals("DaemonSet");
        YamlNode strategy = resource.spec().get(deployment ? "strategy" : "updateStrategy");
        YamlNode type = strategy.get("type");
        YamlNode rolling = strategy.get("rollingUpdate");
        if (KubeFields.dynamic(type)) {
            return;
        }
        if (!type.text().isEmpty() && !type.text().equals("RollingUpdate")) {
            String alternative = deployment ? "Recreate" : "OnDelete";
            if (!type.text().equals(alternative) || KubeFields.present(rolling)) {
                resource.add(Kind.STRATEGY, strategy, "Для контроллера допустимы RollingUpdate"
                        + " и " + alternative + ". Секцию rollingUpdate можно задавать только в первом режиме.");
            }
            return;
        }
        if (!rolling.isMap() || !deployment && !daemon) {
            return;
        }
        YamlNode down = rolling.get("maxUnavailable");
        YamlNode up = rolling.get("maxSurge");
        if (KubeFields.dynamic(down) || KubeFields.dynamic(up)) {
            return;
        }
        long unavailable = budget(down, daemon ? 1 : 25, true);
        long surge = budget(up, daemon ? 0 : 25, daemon);
        if (unavailable < 0 || surge < 0 || unavailable == 0 && surge == 0 || daemon && unavailable > 0 && surge > 0) {
            String reason = daemon ? "Для DaemonSet ровно один из двух параметров должен быть положительным."
                    : "Хотя бы один из них должен быть положительным.";
            resource.add(Kind.ROLLOUT, rolling, "Проверьте maxUnavailable и maxSurge. Допустимы целые числа"
                    + " и проценты. " + reason + " maxUnavailable не должен превышать 100%.");
        }
    }

    public static void disruptionBudget(Resource resource) {
        YamlNode min = resource.spec().get("minAvailable");
        YamlNode max = resource.spec().get("maxUnavailable");
        if (KubeFields.dynamic(min) || KubeFields.dynamic(max)) {
            return;
        }
        if (KubeFields.present(min) && KubeFields.present(max) || budget(min, 0, true) < 0 || budget(max, 0, true) < 0) {
            resource.add(Kind.BUDGET, KubeFields.present(max) ? max : min, "Укажите только одно из полей"
                    + " minAvailable и maxUnavailable. Допустимо целое число от нуля или процент до 100%.");
        }
    }

    private static long budget(YamlNode field, int fallback, boolean bounded) {
        if (!KubeFields.present(field)) {
            return fallback;
        }
        Matcher percent = PERCENT.matcher(field.text());
        if (percent.matches()) {
            long value = Long.parseLong(percent.group(1));
            return bounded && value > 100 ? -1 : value;
        }
        return nonNegativeInt(field) ? KubeFields.integer(field).orElseThrow() : -1;
    }

    private static boolean nonNegativeInt(YamlNode node) {
        long value = KubeFields.integer(node).orElse(-1);
        return value >= 0 && value <= Integer.MAX_VALUE;
    }
}
