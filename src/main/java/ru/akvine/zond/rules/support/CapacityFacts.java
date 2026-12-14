package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import java.util.*;
import java.util.regex.*;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;

@UtilityClass
public class CapacityFacts {
    private static final Pattern OPTIONS =
            Pattern.compile("JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|JAVA_OPTS|_JAVA_OPTIONS");

    private static final Pattern MEMORY = Pattern.compile("(\\d+)([KkMmGgTt]i?)?");
    private static final Pattern HEAP = Pattern.compile("(?:^|\\s)-Xmx(\\d+[kKmMgG]?)(?:\\s|$)");

    public static long bytes(String value, boolean jvm) {
        Matcher match = MEMORY.matcher(value);
        if (!match.matches()) {
            return -1;
        }
        String unit = Objects.toString(match.group(2), "").toUpperCase(Locale.ROOT);
        long number = positive(match.group(1));
        long base = jvm || unit.endsWith("I") ? 1024 : 1000;
        int exponent = unit.isEmpty() ? 0 : "KMGT".indexOf(unit.charAt(0)) + 1;
        for (int i = 0; i < exponent; i++) {
            if (number < 1 || number > Long.MAX_VALUE / base) {
                return -1;
            }
            number *= base;
        }
        return number;
    }

    public Optional<String> heap(YamlNode container) {
        List<String> options = new ArrayList<>();
        for (YamlNode env : container.get("env").items()) {
            if (OPTIONS.matcher(env.get("name").text()).matches()) {
                options.add(env.get("value").text());
            }
        }
        for (String key : List.of("args", "command")) {
            container.get(key).items().forEach(n -> options.add(n.text()));
        }
        List<String> heaps = options.stream()
                .flatMap(v -> HEAP.matcher(v).results())
                .map(m -> m.group(1))
                .distinct()
                .toList();
        return heaps.size() == 1 ? Optional.of(heaps.getFirst()) : Optional.empty();
    }

    public long replicas(Review scan) {
        List<YamlNode> workloads = scan.files(TextFileType.KUBERNETES)
                .flatMap(file -> Kubernetes.documents(file).stream())
                .filter(d -> d.get("kind").is("Deployment") || d.get("kind").is("StatefulSet"))
                .toList();
        if (workloads.isEmpty()) {
            return 1;
        }
        if (workloads.size() != 1) {
            return -1;
        }
        YamlNode n = workloads.getFirst().get("spec").get("replicas");
        return n.exists() ? positive(n.text()) : 1;
    }

    public long duration(ConfigFile file, String key) {
        return file.find(key)
                .filter(p -> !file.isNonProduction(p))
                .map(ConfigProperty::value)
                .map(Evidence::millis)
                .orElse(-1L);
    }

    public List<ConfigFile> production(Review scan) {
        return scan.context().configFiles().stream()
                .filter(f -> !f.isNonProduction() && f.profileLines().isEmpty())
                .filter(f ->
                        f.properties().stream().noneMatch(p -> p.key().equals("spring.config.activate.on-profile")))
                .toList();
    }

    public boolean mismatch(String a, String b) {
        try {
            return !java.time.ZoneId.of(a)
                    .getRules()
                    .equals(java.time.ZoneId.of(b).getRules());
        } catch (java.time.DateTimeException unknown) {
            return false;
        }
    }
}
