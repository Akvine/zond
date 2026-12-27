package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.Review;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/** Запрос сравнивается только с соответствующим лимитом в тех же resources. */
public final class KubeResources {
    public enum Kind {
        QUANTITY, ORDER, MILLI, CPU, MEMORY, INITIAL, PERCENT, HEAP
    }

    public record Amount(YamlNode node, BigDecimal value) {
    }

    private static final List<String> FIELDS = List.of("memory", "cpu", "ephemeral-storage");
    private final FileFindings<Kind> findings = new FileFindings<>(Kind.class);

    private KubeResources(ScanContext context) {
        Kubernetes.Index index = Kubernetes.of(context);
        for (TextFile file : context.textFiles()) {
            if (file.type() == TextFileType.KUBERNETES) {
                for (Kubernetes.Workload workload : index.workloads(file)) {
                    inspect(file.path(), workload);
                }
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        KubeResources checks = context.indexes().module(KubeResources.class, () -> new KubeResources(context));
        checks.findings.report(scan, kind);
    }

    private void inspect(Path file, Kubernetes.Workload workload) {
        YamlNode pod = workload.podSpec().get("resources");
        Optional<Amount> budget = check(file, pod, workload.name());
        for (YamlNode container : workload.allContainers()) {
            String name = container.get("name").text();
            YamlNode own = container.get("resources");
            Optional<Amount> limit = check(file, own, name);
            JvmLaunch launch = JvmLaunch.kubernetes(container);
            Optional<JvmLaunch.Heap> maximum = launch.maximum();
            launch.ignoredPercentage().ifPresent(word -> findings.add(Kind.PERCENT, file, word.line(),
                    name + " задаёт " + word.text().split("=", 2)[0] + " и фиксированный размер той же части кучи."
                            + " JVM отдаст приоритет фиксированному размеру"));
            if (maximum.isEmpty()) {
                continue;
            }
            JvmLaunch.Heap heap = maximum.get();
            if (launch.initial().filter(initial -> initial.bytes() > heap.bytes()).isPresent()) {
                JvmLaunch.Heap initial = launch.initial().orElseThrow();
                findings.add(Kind.INITIAL, file, initial.flag().line(), name + " задаёт " + initial.flag().text()
                        + " больше " + heap.flag().text() + ". HotSpot не запустится с такой конфигурацией");
                continue;
            }
            if (limit.isEmpty() && budget.isEmpty() && !specified(own, "memory") && !specified(pod, "memory")
                    && (specified(own, "cpu") || specified(pod, "cpu"))) {
                findings.add(Kind.MEMORY, file, heap.flag().line(), name + " задаёт " + heap.flag().text()
                        + " и ограничивает CPU. Проверьте лимит памяти пода или контейнера с учётом нативной памяти");
            }
            checkHeap(file, name, heap, minimum(limit, budget));
        }
    }

    private boolean specified(YamlNode resources, String key) {
        YamlNode value = resources.get("limits").get(key);
        return value.exists() && value.scalarType() != YamlNode.ScalarType.NULL;
    }

    private Optional<Amount> minimum(Optional<Amount> first, Optional<Amount> second) {
        if (first.isEmpty()) {
            return second;
        }
        return second.filter(limit -> limit.value().compareTo(first.get().value()) < 0).or(() -> first);
    }

    private void checkHeap(Path file, String name, JvmLaunch.Heap heap, Optional<Amount> memory) {
        memory.filter(m -> m.value().signum() > 0 && BigDecimal.valueOf(heap.bytes()).compareTo(m.value()) >= 0)
                .ifPresent(m -> findings.add(Kind.HEAP, file, m.node(), name + " запускается с " + heap.flag().text()
                        + " (" + heap.bytes() + " байт) при лимите " + m.node().text()
                        + ". Оставьте место для нативной памяти и других процессов"));
    }

    private Optional<Amount> check(Path file, YamlNode resources, String owner) {
        Optional<Amount> memory = Optional.empty();
        if (!resources.isMap()) {
            return memory;
        }
        for (String resource : FIELDS) {
            Optional<Amount> request = amount(file, owner, "requests", resource, resources);
            Optional<Amount> limit = amount(file, owner, "limits", resource, resources);
            if (request.isPresent() && limit.isPresent() && request.get().value().compareTo(limit.get().value()) > 0) {
                findings.add(Kind.ORDER, file, request.get().node(), owner + " запрашивает " + resource + " "
                        + request.get().node().text() + " сверх установленного лимита " + limit.get().node().text()
                        + ". Уменьшите requests или пересмотрите limits");
            }
            if (resource.equals("memory")) {
                memory = limit;
            }
        }
        return memory;
    }

    private Optional<Amount> amount(Path file, String owner, String section, String key, YamlNode resources) {
        YamlNode node = resources.get(section).get(key);
        if (!KubeQuantity.literal(node)) {
            return Optional.empty();
        }
        String text = node.text().strip();
        Optional<BigDecimal> amount = KubeQuantity.parse(text);
        if (amount.isEmpty() || amount.get().signum() < 0) {
            findings.add(Kind.QUANTITY, file, node, owner + " задаёт недопустимое значение " + section + "." + key
                    + ". Используйте неотрицательное количество ресурсов с допустимым суффиксом Kubernetes");
            return Optional.empty();
        }
        BigDecimal value = amount.get();
        if (key.equals("cpu")) {
            if (value.scale() > 3) {
                findings.add(Kind.CPU, file, node, owner + " задаёт " + section + ".cpu с точностью выше 1m."
                        + " Задайте число целых миллиядер с учётом округления");
            }
        } else if (value.signum() > 0 && (text.endsWith("m") || text.endsWith("u") || text.endsWith("n"))) {
            findings.add(Kind.MILLI, file, node, owner + " задаёт " + section + "." + key
                    + " в долях байта (" + value.toPlainString() + " байт). Проверьте, требовались ли M или Mi");
        }
        return Optional.of(new Amount(node, value));
    }
}
