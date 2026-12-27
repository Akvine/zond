package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.deployment.ComposeChecks.Kind;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Память Docker использует двоичные множители для m, MB и MiB. Суффикс Mi здесь неприменим. */
public final class ComposeResources {
    private static final Pattern SIZE = Pattern.compile(
            "(?i)([+]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:e[+-]?\\d{1,3})?) ?(b|[kmgtp](?:i?b)?)?");
    private static final Pattern NUMBER = Pattern.compile("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d{1,3})?");
    private static final Pattern JAVA_OPTS = Pattern.compile(
            "(?<!\\$)\\$(?:JAVA_OPTS\\b|\\{JAVA_OPTS})");
    private static final Set<String> SHELLS = Set.of("sh", "bash", "ash", "dash");
    private static final BigDecimal MAX_SIZE = BigDecimal.valueOf(Long.MAX_VALUE);
    private final TextFile file;
    private final FileFindings<Kind> findings;
    private final String prefix;

    public ComposeResources(TextFile file, FileFindings<Kind> findings, String prefix) {
        this.file = file;
        this.findings = findings;
        this.prefix = prefix;
    }

    public void inspect(YamlNode service, ComposeBuild build) {
        replicas(service);
        YamlNode resources = service.get("deploy").get("resources");
        YamlNode limits = resources.get("limits");
        YamlNode reservations = resources.get("reservations");
        consistent(service.get("cpus"), "cpus", limits, "cpus");
        consistent(service.get("pids_limit"), "pids_limit", limits, "pids");
        memory(service.get("mem_reservation"), "mem_reservation", reservations);
        memory(service.get("memswap_limit"));
        Optional<BigDecimal> limit = memory(service.get("mem_limit"), "mem_limit", limits);
        interpolation(service);
        jvm(service, build, limit);
    }

    private void replicas(YamlNode service) {
        YamlNode scale = service.get("scale");
        YamlNode replicas = service.get("deploy").get("replicas");
        Optional<BigDecimal> direct = number(scale);
        Optional<BigDecimal> deployed = number(replicas);
        if (direct.isPresent() && deployed.isPresent() && direct.get().compareTo(deployed.get()) != 0) {
            add(Kind.SCALE, replicas, "Значения scale и deploy.replicas должны совпадать.");
            return;
        }
        if (ComposeChecks.literal(service.get("container_name"))
                && direct.or(() -> deployed).filter(value -> value.compareTo(BigDecimal.ONE) > 0).isPresent()) {
            add(Kind.NAME, service.get("container_name"),
                    "У нескольких реплик не может быть одного container_name. Уберите фиксированное имя контейнера.");
        }
    }

    private void consistent(YamlNode simple, String field, YamlNode limits, String key) {
        if (!limits.isMap()) {
            return;
        }
        Optional<BigDecimal> nested = limits.get(key).exists() ? number(limits.get(key)) : Optional.of(BigDecimal.ZERO);
        number(simple).filter(value -> value.signum() != 0 && nested.isPresent()
                && value.compareTo(nested.get()) != 0).ifPresent(value ->
                add(Kind.LIMIT, simple, "Согласуйте " + field + " и deploy.resources.limits." + key
                        + ". Отсутствующее значение в заданной секции limits может считаться нулём."));
    }

    private Optional<BigDecimal> memory(YamlNode simple, String field, YamlNode section) {
        Optional<BigDecimal> value = memory(simple);
        YamlNode nested = section.get("memory");
        Optional<BigDecimal> deployed = memory(nested);
        if (value.isPresent() && value.get().signum() > 0 && section.isMap()
                && (!nested.exists() || deployed.isPresent() && value.get().compareTo(deployed.get()) != 0)) {
            String name = field.equals("mem_limit") ? "limits" : "reservations";
            add(Kind.LIMIT, simple, "Согласуйте " + field + " и deploy.resources." + name
                    + ".memory. Сравнение учитывает единицы и нулевое значение по умолчанию.");
            return Optional.empty();
        }
        if (simple.exists() && value.isEmpty() || nested.exists() && deployed.isEmpty()) {
            return Optional.empty();
        }
        return value.filter(bytes -> bytes.signum() > 0).or(() -> deployed.filter(bytes -> bytes.signum() > 0));
    }

    private Optional<BigDecimal> memory(YamlNode node) {
        if (!ComposeChecks.literal(node)) {
            return Optional.empty();
        }
        Optional<BigDecimal> bytes = bytes(node.text());
        if (bytes.isEmpty()) {
            add(Kind.UNITS, node, "Неверная запись объёма памяти Compose. Укажите байты или величину вида"
                    + " 512m, 512MB, 512MiB. Суффиксы Kubernetes Mi и Gi здесь недопустимы.");
        }
        return bytes;
    }

    public static Optional<BigDecimal> bytes(String text) {
        if (text.length() > 96) {
            return Optional.empty();
        }
        Matcher match = SIZE.matcher(text);
        if (!match.matches()) {
            return Optional.empty();
        }
        String suffix = match.group(2);
        int power = suffix == null ? 0 : "BKMGTP".indexOf(Character.toUpperCase(suffix.charAt(0)));
        BigDecimal value = new BigDecimal(match.group(1)).multiply(BigDecimal.valueOf(1L << (10 * power)));
        if (value.compareTo(MAX_SIZE) > 0) {
            return Optional.empty();
        }
        return Optional.of(value.setScale(0, java.math.RoundingMode.DOWN));
    }

    private Optional<BigDecimal> number(YamlNode node) {
        String text = node.text();
        if (text.length() > 96 || !NUMBER.matcher(text).matches()) {
            return Optional.empty();
        }
        return Optional.of(new BigDecimal(text));
    }

    private void jvm(YamlNode service, ComposeBuild build, Optional<BigDecimal> limit) {
        ContainerPlan plan = ContainerPlan.deployment(file, service, build, false, false);
        JvmLaunch jvm = plan.java().jvm();
        if (!plan.java().command().present() && build == null) {
            jvm = JvmLaunch.of(List.of(), ComposeBuild.environment(service), false, true);
        }
        Optional<JvmLaunch.Heap> maximum = jvm.maximum();
        if (maximum.isEmpty() || plan.java().literalLine() > 0) {
            return;
        }
        JvmLaunch.Heap heap = maximum.get();
        if (jvm.initial().filter(initial -> initial.bytes() > heap.bytes()).isPresent()) {
            add(Kind.INITIAL, service, "Начальная куча больше максимальной. Проверьте порядок -Xms,"
                    + " -Xmx и параметров окружения JVM.");
        }
        if (limit.isEmpty()) {
            return;
        }
        int order = BigDecimal.valueOf(heap.bytes()).compareTo(limit.get());
        YamlNode location = service.get("mem_limit");
        if (!location.exists()) {
            location = service.get("deploy").get("resources").get("limits").get("memory");
        }
        if (order > 0) {
            add(Kind.HEAP, location, "Максимум кучи " + heap.bytes() + " байт превышает лимит памяти "
                    + limit.get().toPlainString() + " байт. При росте кучи процесс может быть остановлен.");
        } else if (order == 0) {
            add(Kind.HEADROOM, location, "Максимум кучи равен лимиту памяти контейнера."
                    + " Проверьте, достаточно ли памяти для стеков потоков, метаданных классов и прямых буферов.");
        }
    }

    private void interpolation(YamlNode service) {
        if (!ComposeBuild.environment(service).containsKey("JAVA_OPTS")) {
            return;
        }
        YamlNode entry = service.get("entrypoint");
        YamlNode command = service.get("command");
        List<Word> words = new ArrayList<>();
        for (YamlNode node : List.of(entry, command)) {
            if (node.isList()) {
                node.items().forEach(arg -> words.add(new Word(arg.text(), arg.line())));
            } else if (node.isScalar()) {
                words.addAll(LaunchWords.words(new Word(node.text(), node.line())));
            }
        }
        if (words.size() >= 3 && SHELLS.contains(words.getFirst().basename())
                && words.get(1).text().matches("-[elx]*c") && JAVA_OPTS.matcher(words.get(2).text()).find()) {
            findings.add(Kind.DOLLAR, file.path(), words.get(2).line(), prefix
                    + "Compose подставляет $JAVA_OPTS на стороне запуска проекта. Чтобы переменную environment"
                    + " прочитала оболочка контейнера, проверьте необходимость записи $$JAVA_OPTS.");
        }
    }

    private void add(Kind kind, YamlNode node, String message) {
        findings.add(kind, file.path(), node, prefix + message);
    }
}
