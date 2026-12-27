package ru.akvine.zond.rules.support.retry;

import org.springframework.boot.convert.DurationStyle;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.rules.files.BuildFiles;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.binding.ProfileSettings;
import ru.akvine.zond.rules.support.binding.ProfileSettings.Value;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Эффективные параметры одной политики Resilience4j с учётом именованной базы и профиля. */
public record ResilienceOptions(ProfileSettings settings, String component, String scope, String name, boolean legacy) {
    private static final Pattern ENTRY = Pattern.compile("resilience4j\\.(retry|timelimiter|ratelimiter|bulkhead"
            + "|threadpoolbulkhead|circuitbreaker)\\.(instances|configs)\\.([^.]+)\\.[^.]+");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^:}]+)(?::([^{}]*))?}");

    public record Setting(Value site, String text) {
        public Long integer() {
            if (text == null) {
                return null;
            }
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        public Double decimal() {
            if (text == null) {
                return null;
            }
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        public Duration duration() {
            if (text == null || text.isBlank() || text.length() > 96) {
                return null;
            }
            try {
                return DurationStyle.detectAndParse(text);
            } catch (IllegalArgumentException | ArithmeticException ignored) {
                return null;
            }
        }

        public Long millis() {
            Duration value = duration();
            if (value == null) {
                return null;
            }
            try {
                return value.toMillis();
            } catch (ArithmeticException tooLarge) {
                return null;
            }
        }

        public boolean enabled() {
            return "true".equalsIgnoreCase(text);
        }
    }

    public static List<ResilienceOptions> list(ScanContext context) {
        List<ResilienceOptions> result = new ArrayList<>();
        Boolean version = null;
        for (ProfileSettings group : ProfileSettings.of(context)) {
            if (!group.profile().isBlank() && ConfigFile.isNonProductionProfile(group.profile())) {
                continue;
            }
            Set<String> prefixes = new LinkedHashSet<>();
            for (Map<String, Value> layer : List.of(group.overrides(), group.base())) {
                for (Map.Entry<String, Value> entry : layer.entrySet()) {
                    String key = entry.getKey();
                    if (!key.startsWith("resilience4j.") || TestPaths.isTest(entry.getValue().file())) {
                        continue;
                    }
                    Matcher match = ENTRY.matcher(key);
                    if (match.matches() && prefixes.add(key.substring(0, key.lastIndexOf('.')))) {
                        if (version == null) {
                            version = knownLegacy(context);
                        }
                        result.add(new ResilienceOptions(group, match.group(1), match.group(2), match.group(3), version));
                    }
                }
            }
        }
        return result;
    }

    private static boolean knownLegacy(ScanContext context) {
        List<String> versions = context.textFiles().stream()
                .flatMap(file -> BuildFiles.dependencies(file, context).stream())
                .filter(item -> item.group().equals("io.github.resilience4j") && !item.isTestOnly())
                .map(BuildFiles.Dependency::version).filter(value -> !value.isBlank()).distinct().limit(2).toList();
        return versions.equals(List.of("1.7.0"));
    }

    public ResilienceOptions sibling(String other) {
        return new ResilienceOptions(settings, other, scope, name, legacy);
    }

    public String prefix() {
        return "resilience4j." + component + "." + scope + "." + name + ".";
    }

    public Setting setting(String key) {
        Value direct = settings.get(prefix() + key).orElse(null);
        if (direct == null && scope.equals("instances")) {
            Setting base = global(prefix() + "base-config");
            String group = base.site() == null ? "default" : base.text();
            if (group != null) {
                direct = settings.get("resilience4j." + component + ".configs." + ConfigKeys.normalize(group) + "." + key)
                        .orElse(null);
            }
        }
        return new Setting(direct, resolve(direct));
    }

    public Setting global(String key) {
        Value value = settings.get(key).orElse(null);
        return new Setting(value, resolve(value));
    }

    public boolean explicit(Setting value) {
        return value.site() != null && settings.explicit(value.site().property().key());
    }

    private String resolve(Value initial) {
        if (initial == null) {
            return null;
        }
        String text = initial.raw();
        for (int step = 0; step < 12; step++) {
            Matcher match = PLACEHOLDER.matcher(text);
            if (!match.matches()) {
                return text;
            }
            Value target = settings.get(match.group(1)).orElse(null);
            if (target == null) {
                return match.group(2);
            }
            text = target.raw();
        }
        return null;
    }
}
