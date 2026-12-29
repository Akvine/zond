package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation.Step;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.privacy.CredentialValues.Kind;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** От потребителя пароля до строки, где хранится его значение. Индекс принадлежит одному модулю. */
public final class CredentialLinks {
    public record Location(Path file, int line) {
    }

    public record Finding(Location source, boolean weak, boolean fallback, List<Step> path) {
    }

    public record Setting(ConfigFile file, ConfigProperty property, boolean conditional) {
        public Step step(String action) {
            return new Step(file.path(), property.line(), action, 0);
        }

        @Override
        public String toString() {
            return "Setting[line=" + property.line() + "]";
        }
    }

    private static final int MAX_DEPTH = 12;
    private static final int MAX_VISITS = 96;
    private final Map<String, List<Setting>> exact = new HashMap<>();
    private final Map<String, List<Setting>> relaxed = new HashMap<>();
    private final Map<Location, Finding> findings = new LinkedHashMap<>();
    private final RedactionDictionary redactions;

    public CredentialLinks(List<ConfigFile> files, RedactionDictionary redactions) {
        this.redactions = redactions;
        for (ConfigFile file : files) {
            if (file.isNonProduction()) {
                continue;
            }
            boolean profiled = !ConfigKeys.profile(file.path()).isEmpty();
            for (List<ConfigProperty> document : file.documents()) {
                boolean conditional = profiled || document.stream().anyMatch(property ->
                        property.key().equals("spring.config.activate.on-profile") || property.key().equals("spring.profiles"));
                Set<String> seen = new HashSet<>();
                for (ConfigProperty property : document.reversed()) {
                    String key = property.key();
                    if (key.isBlank() || key.length() > 512 || file.profileLines().contains(property.line()) || !seen.add(key)) {
                        continue;
                    }
                    Setting setting = new Setting(file, property, conditional);
                    exact.computeIfAbsent(key, unused -> new ArrayList<>()).add(setting);
                    relaxed.computeIfAbsent(ConfigKeys.normalize(key), unused -> new ArrayList<>()).add(setting);
                }
            }
        }
    }

    public static List<Finding> linked(ScanContext context) {
        if (context.configFiles().isEmpty()) {
            return List.of();
        }
        CredentialLinks links = new CredentialLinks(context.configFiles(), RedactionDictionary.of(context));
        links.settings();
        if (!links.exact.isEmpty() && !context.sources().isEmpty()) {
            new JavaSettingUses(links).collect(context);
        }
        return links.results();
    }

    public List<Finding> results() {
        return List.copyOf(findings.values());
    }

    public void settings() {
        for (Map.Entry<String, List<Setting>> entry : exact.entrySet()) {
            if (!CredentialValues.secretKey(entry.getKey())) {
                continue;
            }
            for (Setting setting : entry.getValue()) {
                String text = setting.property().value();
                if (text != null && text.contains("${")) {
                    template(text, setting.step("Подстановка в настройку учётных данных"));
                }
            }
        }
    }

    public void template(String text, Step destination) {
        new Trace(destination).template(text, false, 0);
    }

    public void read(String key, Step destination, boolean relaxedBinding) {
        if (!key.isBlank() && key.length() <= 512) {
            new Trace(destination).visit(key, relaxedBinding, false, 0);
        }
    }

    public final class Trace {
        private final List<Step> steps = new ArrayList<>();
        private final Set<String> path = new HashSet<>();
        private int remaining = MAX_VISITS;

        public Trace(Step destination) {
            steps.add(destination);
        }

        public void template(String raw, boolean fallback, int depth) {
            if (--remaining < 0 || depth > MAX_DEPTH || raw == null || raw.length() > 16_384) {
                return;
            }
            String text = CredentialValues.unquote(raw.strip());
            if (!text.startsWith("${") || PrivateSettings.close(text, 2) != text.length() - 1) {
                return;
            }
            int split = CredentialValues.separator(text);
            String key = text.substring(2, split < 0 ? text.length() - 1 : split).strip();
            if (key.isEmpty() || key.length() > 512 || key.indexOf('{') >= 0) {
                return;
            }
            boolean present = visit(key, false, fallback, depth);
            if (!present && split >= 0) {
                template(text.substring(split + 1, text.length() - 1), true, depth + 1);
            }
        }

        public boolean visit(String key, boolean relaxedBinding, boolean fallback, int depth) {
            List<Setting> entries = relaxedBinding ? relaxed.get(ConfigKeys.normalize(key)) : exact.get(key);
            if (entries == null) {
                return false;
            }
            if (depth >= MAX_DEPTH || remaining <= 0 || !path.add(key)) {
                return true;
            }
            boolean present = false;
            for (Setting setting : entries) {
                if (--remaining < 0) {
                    break;
                }
                present |= !setting.conditional();
                ConfigProperty property = setting.property();
                String value = property.value();
                Kind kind = CredentialValues.classify("password", value);
                if (kind != Kind.ABSENT && !CredentialValues.secretKey(property.key())) {
                    report(setting, kind, fallback);
                }
                if (value != null && value.contains("${")) {
                    steps.add(setting.step("Промежуточная ссылка в настройках"));
                    template(value, fallback, depth + 1);
                    steps.removeLast();
                }
            }
            path.remove(key);
            return present;
        }

        public void report(Setting setting, Kind kind, boolean fallback) {
            ConfigProperty property = setting.property();
            Location location = new Location(setting.file().path(), property.line());
            boolean alternative = fallback || kind == Kind.FALLBACK;
            Finding previous = findings.get(location);
            if (previous != null && (!previous.fallback() || alternative)) {
                return;
            }
            redactions.credential(property.value());
            List<Step> route = new ArrayList<>(steps);
            route.add(setting.step("В настройке записан литерал"));
            Collections.reverse(route);
            findings.put(location, new Finding(location, kind == Kind.DEFAULT, alternative, List.copyOf(route)));
        }
    }
}
