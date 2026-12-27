package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Kind;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Resource;

import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Параметры задания находятся в spec Job либо внутри spec.jobTemplate.spec CronJob. */
public final class BatchChecks {
    private static final Set<String> POLICIES = Set.of("Allow", "Forbid", "Replace");
    private static final Pattern ZONE_PART = Pattern.compile("[A-Za-z0-9._+][A-Za-z0-9._+-]{0,13}");
    private static final Set<String> ZONES = ZoneId.getAvailableZoneIds();
    private static final List<String> FIELDS = List.of("parallelism", "completions", "backoffLimit",
            "backoffLimitPerIndex", "maxFailedIndexes", "ttlSecondsAfterFinished", "activeDeadlineSeconds");

    private BatchChecks() {
    }

    public static void inspect(Resource resource, Kubernetes.Workload workload) {
        YamlNode spec = resource.spec();
        boolean cron = workload.kind().equals("CronJob");
        if (cron) {
            cron(resource, spec);
        }
        YamlNode job = cron ? spec.get("jobTemplate").get("spec") : spec;
        for (String field : FIELDS) {
            if (invalidNumber(job.get(field), field.equals("activeDeadlineSeconds") ? 1 : 0)) {
                resource.add(Kind.JOB, job.get(field), "Проверьте " + field
                        + ". Срок выполнения должен быть положительным, остальные счётчики неотрицательными.");
                return;
            }
        }
        YamlNode mode = job.get("completionMode");
        if (!KubeFields.dynamic(mode) && !indexed(job, mode.text(), cron)) {
            resource.add(Kind.JOB, mode.exists() ? mode : job, "Проверьте completionMode и completions."
                    + " Для backoffLimitPerIndex нужен режим Indexed, для maxFailedIndexes"
                    + " нужен backoffLimitPerIndex. Проверьте также число индексов и parallelism.");
        }
    }

    private static boolean invalidNumber(YamlNode field, int minimum) {
        return KubeFields.present(field) && !KubeFields.dynamic(field)
                && KubeFields.integer(field).orElse(-1) < minimum;
    }

    private static boolean indexed(YamlNode job, String mode, boolean cron) {
        YamlNode limit = job.get("maxFailedIndexes");
        boolean perIndex = KubeFields.present(job.get("backoffLimitPerIndex"));
        if (!mode.equals("Indexed")) {
            return (mode.isEmpty() || mode.equals("NonIndexed")) && !perIndex
                    && !KubeFields.present(limit) && !KubeFields.present(job.get("successPolicy"));
        }
        YamlNode completions = job.get("completions");
        YamlNode parallelism = job.get("parallelism");
        if (KubeFields.dynamic(completions) || KubeFields.dynamic(parallelism) || KubeFields.dynamic(limit)) {
            return true;
        }
        boolean implicitSingle = !cron && !KubeFields.present(parallelism);
        long total = KubeFields.integer(completions).orElse(implicitSingle ? 1 : -1);
        long workers = KubeFields.integer(parallelism).orElse(1);
        long failures = KubeFields.integer(limit).orElse(0);
        if (total < 0 || workers > 100_000 || KubeFields.present(limit) && !perIndex
                || failures > total || failures > 100_000) {
            return false;
        }
        return total <= 100_000 || !perIndex
                || KubeFields.present(limit) && workers <= 10_000 && failures <= 10_000;
    }

    private static void cron(Resource resource, YamlNode spec) {
        for (String field : List.of("startingDeadlineSeconds", "successfulJobsHistoryLimit", "failedJobsHistoryLimit")) {
            if (invalidNumber(spec.get(field), 0)) {
                resource.add(Kind.JOB, spec.get(field), field + " должно быть неотрицательным целым числом.");
            }
        }
        YamlNode policy = spec.get("concurrencyPolicy");
        if (KubeFields.present(policy) && !KubeFields.dynamic(policy) && !policy.text().isEmpty()
                && !POLICIES.contains(policy.text())) {
            resource.add(Kind.POLICY, policy, "Допустимы политики Allow, Forbid и Replace.");
        }
        YamlNode field = spec.get("schedule");
        String schedule = field.text();
        if (!schedule.contains("{{") && !schedule.contains("$") && !schedule.contains("<<")
                && !KubeCron.valid(schedule)) {
            resource.add(Kind.SCHEDULE, field.exists() ? field : spec, "Проверьте пятикомпонентное расписание"
                    + " без поля секунд либо стандартную сокращённую форму. Часовой пояс укажите через spec.timeZone.");
        }
        YamlNode zone = spec.get("timeZone");
        if (KubeFields.present(zone) && !KubeFields.dynamic(zone) && !validZone(zone.text())) {
            resource.add(Kind.ZONE, zone, "Проверьте имя часового пояса IANA, например Europe/Moscow."
                    + " Local и неявное локальное время недопустимы. Версии базы часовых поясов могут различаться.");
        }
    }

    private static boolean validZone(String zone) {
        if (zone.equalsIgnoreCase("Local") || zone.isBlank()) {
            return false;
        }
        for (String part : zone.split("/", -1)) {
            if (part.equals(".") || part.equals("..") || !ZONE_PART.matcher(part).matches()) {
                return false;
            }
        }
        return ZONES.contains(zone) || zone.equals("UTC") || zone.equals("GMT")
                || Set.of("EST", "HST", "MST", "ROC", "Factory").contains(zone);
    }
}
