package ru.akvine.zond.rules.support;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;

import java.util.List;

public final class CapacityFacts {
    private CapacityFacts() {
    }

    public static long replicas(Review scan) {
        List<YamlNode> workloads = scan.files(TextFileType.KUBERNETES)
                .flatMap(file -> Kubernetes.of(scan.context()).documents(file).stream())
                .filter(d -> d.get("kind").is("Deployment") || d.get("kind").is("StatefulSet"))
                .toList();
        if (workloads.isEmpty()) {
            return 1;
        }
        if (workloads.size() != 1) {
            return -1;
        }
        YamlNode n = workloads.getFirst().get("spec").get("replicas");
        return n.exists() ? Evidence.positive(n.text()) : 1;
    }

    public static long duration(ConfigFile file, String key) {
        return file.find(key)
                .filter(p -> !file.isNonProduction(p))
                .map(ConfigProperty::value)
                .map(Evidence::millis)
                .orElse(-1L);
    }

    public static List<ConfigFile> production(Review scan) {
        return scan.context().configFiles().stream()
                .filter(f -> !f.isNonProduction() && f.profileLines().isEmpty())
                .filter(f ->
                        f.properties().stream().noneMatch(p -> p.key().equals("spring.config.activate.on-profile")))
                .toList();
    }

    public static boolean mismatch(String a, String b) {
        try {
            return !java.time.ZoneId.of(a)
                    .getRules()
                    .equals(java.time.ZoneId.of(b).getRules());
        } catch (java.time.DateTimeException unknown) {
            return false;
        }
    }
}
