package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.Review;

import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

/** Семантика ProbeHandler и значений по умолчанию после загрузки манифеста. */
public final class KubeProbes {
    public enum Kind {
        ACTION, COMMAND, PORT, REFERENCE, HTTP, TIME, SUCCESS, TERMINATION, INIT, DELAY
    }

    private static final List<String> PROBES = List.of("startupProbe", "readinessProbe", "livenessProbe");
    private static final List<String> HANDLERS = List.of("exec", "httpGet", "tcpSocket", "grpc");
    private static final List<String> TIMING = List.of("initialDelaySeconds", "timeoutSeconds", "periodSeconds",
            "failureThreshold", "successThreshold");
    private static final Pattern HEADER = Pattern.compile("[-A-Za-z0-9]+");
    private final FileFindings<Kind> findings = new FileFindings<>(Kind.class);

    private KubeProbes(ScanContext context) {
        Kubernetes.Index index = Kubernetes.of(context);
        for (TextFile file : context.textFiles()) {
            if (file.type() != TextFileType.KUBERNETES) {
                continue;
            }
            for (Kubernetes.Workload workload : index.workloads(file)) {
                for (YamlNode container : workload.containers()) {
                    inspect(file.path(), workload.podSpec(), container, false);
                }
                for (YamlNode init : workload.podSpec().get("initContainers").items()) {
                    boolean oneShot = !init.get("restartPolicy").text().equals("Always")
                            && !KubeFields.dynamic(init.get("restartPolicy"));
                    inspect(file.path(), workload.podSpec(), init, oneShot);
                }
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        KubeProbes checks = context.indexes().module(KubeProbes.class, () -> new KubeProbes(context));
        checks.findings.report(scan, kind);
    }

    private void inspect(Path file, YamlNode spec, YamlNode container, boolean init) {
        String name = container.get("name").text();
        for (String key : PROBES) {
            YamlNode probe = container.get(key);
            if (!KubeFields.present(probe) || KubeFields.dynamic(probe)) {
                continue;
            }
            if (init) {
                invalidInit(file, name, key, probe);
                continue;
            }
            String label = name + " " + key;
            timing(file, probe, label, key.equals("readinessProbe"));
            handler(file, probe, label, container);
        }
        YamlNode lifecycle = container.get("lifecycle");
        if (init && KubeFields.present(lifecycle)) {
            invalidInit(file, name, "lifecycle", lifecycle);
        } else if (lifecycle.get("preStop").isMap()) {
            TerminationWindow.of(spec, container).filter(TerminationWindow::exhausted).ifPresent(window ->
                    findings.add(Kind.DELAY, file, window.hook(), name + " ожидает в preStop "
                            + window.delay().toPlainString() + " с при общем периоде завершения "
                            + window.seconds() + " с. Оставьте время на обработку SIGTERM"));
        }
    }

    private void invalidInit(Path file, String container, String key, YamlNode node) {
        findings.add(Kind.INIT, file, node, container + " объявляет " + key
                + " в initContainers. Это допустимо только для постоянно работающего контейнера с restartPolicy Always");
    }

    private void timing(Path file, YamlNode probe, String label, boolean readiness) {
        for (String key : TIMING) {
            YamlNode value = probe.get(key);
            if (!KubeFields.present(value) || KubeFields.dynamic(value)) {
                continue;
            }
            // При значении 0 API подставляет стандартный порог до валидации.
            long number = KubeFields.integer(value).orElse(-1);
            if (number < 0 || number > Integer.MAX_VALUE) {
                findings.add(Kind.TIME, file, value, label + " требует для " + key
                        + " неотрицательное целое число в диапазоне int32 без кавычек");
            } else if (!readiness && key.equals("successThreshold") && number > 1) {
                findings.add(Kind.SUCCESS, file, value, label + " требует successThreshold равный 1."
                        + " Порог выше 1 можно использовать в readinessProbe");
            }
        }
        YamlNode grace = probe.get("terminationGracePeriodSeconds");
        if (KubeFields.present(grace) && !KubeFields.dynamic(grace)
                && (readiness || KubeFields.integer(grace).orElse(-1) <= 0)) {
            findings.add(Kind.TERMINATION, file, grace, label + (readiness
                    ? " не завершает контейнер. Уберите terminationGracePeriodSeconds"
                    : " требует положительное целое значение terminationGracePeriodSeconds"));
        }
    }

    private void handler(Path file, YamlNode probe, String label, YamlNode container) {
        List<String> actions = HANDLERS.stream().filter(key -> KubeFields.present(probe.get(key))).toList();
        if (actions.size() != 1) {
            findings.add(Kind.ACTION, file, probe, label + " требует ровно одно действие из " + HANDLERS
                    + ". Найдено " + actions.size());
            return;
        }
        String method = actions.getFirst();
        YamlNode action = probe.get(method);
        if (KubeFields.dynamic(action)) {
            return;
        }
        if (method.equals("exec")) {
            YamlNode command = action.get("command");
            if (command.items().isEmpty() || command.items().getFirst().text().isBlank()
                    || command.items().stream().anyMatch(word -> word.scalarType() != YamlNode.ScalarType.STRING)) {
                findings.add(Kind.COMMAND, file, action, label + " ожидает exec.command"
                        + " со списком строк и именем исполняемого файла в начале");
            }
            return;
        }
        if (method.equals("httpGet")) {
            http(file, label, action);
        }
        YamlNode port = action.get("port");
        if (KubeFields.dynamic(port) || KubeFields.portNumber(port)) {
            return;
        }
        if (method.equals("grpc") || !KubeFields.portName(port)) {
            String alternative = method.equals("grpc") ? "" : " или корректное имя порта контейнера";
            findings.add(Kind.PORT, file, port.exists() ? port : action, label + " ожидает " + method
                    + ".port от 1 до 65535 без кавычек" + alternative);
        } else if (container.get("ports").items().stream().map(entry -> entry.get("name"))
                .noneMatch(name -> KubeFields.dynamic(name) || name.text().equals(port.text()))) {
            findings.add(Kind.REFERENCE, file, port, label + " не найдёт порт " + port.text()
                    + ". Объявите это имя в ports того же контейнера или задайте номер");
        }
    }

    private void http(Path file, String label, YamlNode action) {
        YamlNode scheme = action.get("scheme");
        if (KubeFields.present(scheme) && !KubeFields.dynamic(scheme) && !scheme.text().isEmpty()
                && !scheme.text().equals("HTTP") && !scheme.text().equals("HTTPS")) {
            findings.add(Kind.HTTP, file, scheme, label + " допускает только HTTP или HTTPS в httpGet.scheme");
        }
        for (YamlNode header : action.get("httpHeaders").items()) {
            YamlNode name = header.get("name");
            if (!KubeFields.dynamic(name) && !HEADER.matcher(name.text()).matches()) {
                findings.add(Kind.HTTP, file, header, label
                        + " допускает в имени заголовка только латинские буквы, цифры и дефис");
            }
        }
    }
}
