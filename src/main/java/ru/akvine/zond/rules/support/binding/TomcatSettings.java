package ru.akvine.zond.rules.support.binding;

import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.convert.ConversionException;
import org.springframework.util.unit.DataSize;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.SpringVersions.Version;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.binding.ProfileSettings.Value;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Сначала связывание настроек, затем фактическое применение ограничений коннектором Tomcat. */
public final class TomcatSettings {
    private static final String VIRTUAL = "spring.threads.virtual.enabled";
    private static final String MAX = TomcatOption.MAX.key();
    private static final String MIN = TomcatOption.MIN.key();
    private static final int DEFAULT_MAX = 200;
    private static final int MAX_INDIRECTIONS = 16;

    public enum Kind {
        UNSUPPORTED, BINDING, IGNORED, SPARE, SIZE, TIMEOUT, PRECISION, VIRTUAL
    }

    public record Problem(Kind kind, Value value, String message) {
    }

    private final Set<Problem> problems = new LinkedHashSet<>();

    private TomcatSettings(Review scan) {
        BootModules modules = BootModules.of(scan.context());
        for (ProfileSettings group : ProfileSettings.of(scan.context())) {
            for (Map.Entry<String, Value> entry : group.overrides().entrySet()) {
                TomcatOption option = TomcatOption.named(entry.getKey());
                if (option != null) {
                    inspect(group, entry.getValue(), option, modules);
                }
            }
            if (group.explicit(VIRTUAL)) {
                inheritedThreads(group, modules);
            }
            if (group.changes(MIN, MAX, VIRTUAL)) {
                capacity(group, modules);
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        TomcatSettings settings = scan.context().indexes().module(TomcatSettings.class, () -> new TomcatSettings(scan));
        for (Problem problem : settings.problems) {
            if (problem.kind() == kind) {
                problem.value().report(scan, problem.message());
            }
        }
    }

    private void inspect(ProfileSettings group, Value value, TomcatOption option, BootModules modules) {
        Version version = modules.version(value.file()).orElse(null);
        if (!option.effective(version)) {
            if (version != null) {
                add(Kind.UNSUPPORTED, value, option.unsupported());
            }
            return;
        }
        Optional<String> raw = resolve(group, value);
        if (raw.isEmpty()) {
            return;
        }
        Object bound;
        try {
            bound = ApplicationConversionService.getSharedInstance().convert(raw.get(), option.type());
        } catch (ConversionException invalid) {
            add(Kind.BINDING, value, "Стандартный конвертер Spring Boot не может преобразовать значение в "
                    + option.type().getSimpleName());
            return;
        }
        if (bound instanceof Duration duration) {
            duration(value, duration);
        } else if (bound instanceof DataSize size) {
            if (!fits(size.toBytes())) {
                add(Kind.SIZE, value, "Число байтов выходит за границы int. До коннектора дойдёт другое ограничение");
            } else if (option.ignored(size.toBytes())) {
                ignored(value);
            }
        } else if (bound instanceof Integer number) {
            if (option.worker() && virtual(group, version)) {
                virtualWarning(value, option);
            } else if (option.ignored(number)) {
                ignored(value);
            }
        }
    }

    private void duration(Value value, Duration duration) {
        try {
            long millis = duration.toMillis();
            if (!fits(millis)) {
                add(Kind.TIMEOUT, value, "Длительность не помещается в int после пересчёта в миллисекунды");
            } else if (millis == 0 && !duration.isZero()) {
                add(Kind.PRECISION, value, "Коннектор принимает целые миллисекунды. Указанная длительность станет нулевой");
            }
        } catch (ArithmeticException overflow) {
            add(Kind.TIMEOUT, value, "Переполнение при пересчёте в миллисекунды");
        }
    }

    private void inheritedThreads(ProfileSettings group, BootModules modules) {
        Value toggle = group.get(VIRTUAL).orElseThrow();
        Version version = modules.version(toggle.file()).orElse(null);
        if (!virtual(group, version)) {
            return;
        }
        for (TomcatOption option : Set.of(TomcatOption.MIN, TomcatOption.MAX, TomcatOption.QUEUE)) {
            if (option.effective(version) && !group.explicit(option.key()) && group.get(option.key()).isPresent()) {
                virtualWarning(toggle, option);
            }
        }
    }

    private void capacity(ProfileSettings group, BootModules modules) {
        Value min = group.get(MIN).orElse(null);
        if (min == null) {
            return;
        }
        Version version = modules.version(min.file()).orElse(null);
        if (!TomcatOption.MIN.effective(version) || virtual(group, version)) {
            return;
        }
        Optional<Value> max = group.get(MAX);
        Optional<Integer> maximum = max.isEmpty() ? Optional.of(DEFAULT_MAX) : integer(group, max.get());
        Optional<Integer> spare = integer(group, min);
        if (maximum.isPresent() && spare.isPresent() && maximum.get() > 0 && spare.get() > maximum.get()) {
            Value site = group.explicit(MIN) ? min : max.filter(value -> group.explicit(MAX)).orElse(min);
            add(Kind.SPARE, site, "threads.min-spare превышает threads.max. Tomcat оставит не более "
                    + maximum.get() + " резервных потоков");
        }
    }

    private Optional<Integer> integer(ProfileSettings group, Value entry) {
        try {
            return resolve(group, entry).map(value ->
                    ApplicationConversionService.getSharedInstance().convert(value, Integer.class));
        } catch (ConversionException invalid) {
            return Optional.empty();
        }
    }

    private Optional<String> resolve(ProfileSettings group, Value property) {
        String raw = property.raw();
        if (raw.startsWith("${")) {
            Set<String> visited = new HashSet<>();
            while (raw.startsWith("${") && raw.endsWith("}")) {
                String name = raw.substring(2, raw.length() - 1);
                int separator = name.indexOf(':');
                String key = ConfigKeys.normalize(separator < 0 ? name : name.substring(0, separator));
                if (visited.size() >= MAX_INDIRECTIONS || !visited.add(key)) {
                    return Optional.empty();
                }
                Value referenced = group.get(key).orElse(null);
                if (referenced == null) {
                    return Optional.empty();
                }
                raw = referenced.raw();
            }
        }
        if (raw.isEmpty() || raw.contains("${") || raw.contains("#{") || raw.contains("{{")
                || raw.startsWith("@") || raw.startsWith("ENC(")) {
            return Optional.empty();
        }
        return Optional.of(raw);
    }

    private boolean virtual(ProfileSettings group, Version version) {
        return version != null && version.isAtLeast(3, 2, 0)
                && group.get(VIRTUAL).flatMap(value -> resolve(group, value)).filter("true"::equalsIgnoreCase).isPresent();
    }

    private void virtualWarning(Value value, TomcatOption option) {
        add(Kind.VIRTUAL, value, "При включённых виртуальных потоках стандартный исполнитель Tomcat не использует "
                + option.key());
    }

    private void ignored(Value value) {
        add(Kind.IGNORED, value, "Spring Boot и Tomcat сохранят исходный лимит коннектора. Укажите положительное значение");
    }

    private boolean fits(long value) {
        return value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE;
    }

    private void add(Kind kind, Value value, String message) {
        problems.add(new Problem(kind, value, message));
    }
}
