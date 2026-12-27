package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Kind;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads.Resource;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Имена контейнеров общие для пода, пути и имена портов локальны для контейнера. */
public final class PodLayout {
    private static final Set<String> PROTOCOLS = Set.of("TCP", "UDP", "SCTP");
    private static final Set<String> POLICIES = Set.of("Always", "OnFailure", "Never");
    private final Resource resource;
    private final Kubernetes.Workload workload;
    private final Set<String> volumes = new HashSet<>();
    private final Set<String> names = new HashSet<>();
    private boolean variableVolume;

    public PodLayout(Resource resource, Kubernetes.Workload workload) {
        this.resource = resource;
        this.workload = workload;
    }

    public void inspect() {
        YamlNode pod = workload.podSpec();
        for (YamlNode volume : pod.get("volumes").items()) {
            volume(volume, true);
        }
        if (workload.kind().equals("StatefulSet")) {
            for (YamlNode claim : resource.spec().get("volumeClaimTemplates").items()) {
                volume(claim.get("metadata"), false);
            }
        }
        if (pod.get("containers").isList() && workload.containers().isEmpty()) {
            resource.add(Kind.CONTAINER, pod.get("containers"), "Нужен хотя бы один основной контейнер.");
        }
        restart(pod);
        Set<String> hostPorts = new HashSet<>();
        for (YamlNode container : workload.containers()) {
            container(container, false, hostPorts);
        }
        for (YamlNode init : pod.get("initContainers").items()) {
            container(init, true, new HashSet<>());
        }
    }

    private void volume(YamlNode volume, boolean declared) {
        YamlNode name = volume.get("name");
        if (KubeFields.dynamic(name)) {
            variableVolume = true;
        } else if (!KubeWorkloads.validName(name.text())) {
            resource.add(Kind.VOLUME, volume, "Укажите имя тома в формате метки DNS из 1–63 символов.");
        } else if (!volumes.add(name.text()) && declared) {
            resource.add(Kind.VOLUME, name, "Имя тома повторяется в spec.volumes.");
        }
    }

    private void restart(YamlNode pod) {
        YamlNode policy = pod.get("restartPolicy");
        if (KubeFields.dynamic(policy)) {
            return;
        }
        String value = policy.text().isEmpty() ? "Always" : policy.text();
        if (workload.kind().equals("Job") || workload.kind().equals("CronJob")) {
            YamlNode spec = workload.kind().equals("CronJob")
                    ? resource.spec().get("jobTemplate").get("spec") : resource.spec();
            if (!value.equals("Never") && (!value.equals("OnFailure") || KubeFields.present(spec.get("podFailurePolicy")))) {
                resource.add(Kind.RESTART, policy.exists() ? policy : pod,
                        "Для задания нужен restartPolicy Never или OnFailure. С podFailurePolicy допустим только Never.");
            }
        } else if (!POLICIES.contains(value) || !workload.kind().equals("Pod") && !value.equals("Always")) {
            resource.add(Kind.RESTART, policy, "Политика перезапуска не подходит этому виду нагрузки."
                    + " У контроллера долгоживущих подов допустимо Always.");
        }
    }

    private void container(YamlNode container, boolean init, Set<String> hostPorts) {
        YamlNode name = container.get("name");
        if (!KubeFields.dynamic(name) && (!KubeWorkloads.validName(name.text()) || !names.add(name.text()))) {
            resource.add(Kind.CONTAINER, name.exists() ? name : container, "Укажите уникальное имя контейнера"
                    + " в формате метки DNS. Учитываются и initContainers.");
        }
        YamlNode restart = container.get("restartPolicy");
        if (init && KubeFields.present(restart) && !KubeFields.dynamic(restart) && !restart.text().equals("Always")) {
            resource.add(Kind.RESTART, restart, "У init-контейнера явно задаётся только restartPolicy Always."
                    + " Уберите поле для обычного этапа инициализации.");
        }
        Set<String> paths = new HashSet<>();
        for (YamlNode mount : container.get("volumeMounts").items()) {
            reference(mount);
            YamlNode path = mount.get("mountPath");
            if (!KubeFields.dynamic(path) && (path.text().isEmpty() || !paths.add(path.text()))) {
                resource.add(Kind.PATH, path.exists() ? path : mount, "Путь mountPath должен быть непустым"
                        + " и уникальным внутри контейнера.");
            }
            YamlNode sub = mount.get("subPath");
            YamlNode expression = mount.get("subPathExpr");
            if (!sub.text().isEmpty() && !expression.text().isEmpty() || invalidPath(sub) || invalidPath(expression)) {
                resource.add(Kind.SUBPATH, mount,
                        "Задайте только один из subPath и subPathExpr. Путь должен быть относительным без сегмента '..'.");
            }
        }
        for (YamlNode device : container.get("volumeDevices").items()) {
            reference(device);
        }
        ports(container, init, hostPorts);
    }

    private void reference(YamlNode mount) {
        YamlNode name = mount.get("name");
        if (!KubeFields.dynamic(name) && !variableVolume && !volumes.contains(name.text())) {
            resource.add(Kind.MOUNT, name.exists() ? name : mount, "Подключаемый том не найден в volumes"
                    + " или volumeClaimTemplates этого шаблона.");
        }
    }

    private boolean invalidPath(YamlNode path) {
        String text = path.text();
        return text.startsWith("/") || List.of(text.split("/")).contains("..");
    }

    private void ports(YamlNode container, boolean init, Set<String> hostPorts) {
        Set<String> portNames = new HashSet<>();
        boolean hostNetwork = !init && workload.podSpec().get("hostNetwork").is("true");
        for (YamlNode port : container.get("ports").items()) {
            YamlNode name = port.get("name");
            YamlNode host = port.get("hostPort");
            YamlNode number = port.get("containerPort");
            if (KubeFields.dynamic(name) || KubeFields.dynamic(host) || KubeFields.dynamic(number)
                    || KubeFields.dynamic(port.get("protocol"))) {
                continue;
            }
            long hostPort = KubeFields.present(host) ? KubeFields.integer(host).orElse(-1) : 0;
            String protocol = protocol(port);
            boolean validName = name.text().isEmpty() || KubeFields.portName(name) && portNames.add(name.text());
            if (!validName || !KubeFields.portNumber(number) || hostPort < 0 || hostPort > 65_535
                    || !PROTOCOLS.contains(protocol)) {
                resource.add(Kind.PORT, port, "Проверьте номер порта (1–65535), протокол TCP, UDP или SCTP"
                        + " и уникальное короткое имя порта контейнера.");
                continue;
            }
            if (hostNetwork && hostPort == 0) {
                hostPort = KubeFields.integer(number).orElseThrow();
            }
            if (hostNetwork && hostPort != KubeFields.integer(number).orElseThrow()) {
                resource.add(Kind.HOST, host, "При hostNetwork порт узла должен совпадать с containerPort.");
            } else if (hostPort > 0 && !KubeFields.dynamic(port.get("hostIP"))
                    && !hostPorts.add(protocol + "/" + port.get("hostIP").text() + "/" + hostPort)) {
                resource.add(Kind.HOST, port, "Такой hostPort уже занят в поде с тем же протоколом и hostIP.");
            }
        }
    }

    public static String protocol(YamlNode port) {
        String protocol = port.get("protocol").text();
        return protocol.isEmpty() ? "TCP" : protocol;
    }

    public static boolean validProtocol(YamlNode port) {
        return PROTOCOLS.contains(protocol(port));
    }
}
