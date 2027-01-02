package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import java.util.*;
import org.springframework.core.env.Profiles;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.rules.files.ConfigKeys;

/** Условия конкретной части проекта. Неопределённая настройка не устраняет кандидата. */
public final class SpringConditions {
    public enum Match {
        YES,
        NO,
        UNKNOWN
    }

    private static final DataKey<SpringConditions> KEY = new DataKey<>() {};
    private static final SpringConditions EMPTY = new SpringConditions(Map.of(), List.of());
    private static final String UNKNOWN = "${ambiguous}";
    private final Map<String, String> values;
    private final Set<String> profiles;

    private SpringConditions(Map<String, String> values, List<String> profiles) {
        this.values = Map.copyOf(values);
        this.profiles = Set.copyOf(profiles);
    }

    public static SpringConditions of(ScanContext context) {
        return context.indexes().module(SpringConditions.class, () -> resolve(context));
    }

    public static SpringConditions resolve(ScanContext context) {
        return resolve(context, List.of());
    }

    public static SpringConditions resolve(ScanContext context, List<String> selected) {
        List<ConfigFile> files = context.configFiles().stream()
                .filter(file -> !TestPaths.isTest(file.path()))
                .filter(file -> !ConfigKeys.profile(file.path()).isEmpty() || !file.isNonProduction())
                .toList();
        Map<String, String> base = new HashMap<>();
        for (ConfigFile file : files) {
            if (ConfigKeys.profile(file.path()).isEmpty()) {
                for (List<ConfigProperty> document : file.documents()) {
                    if (activators(document).isEmpty()) {
                        for (ConfigProperty property : document) {
                            if (property.value() != null && property.key().startsWith("spring.profiles.")) {
                                base.merge(property.key(), property.value(), SpringConditions::agree);
                            }
                        }
                    }
                }
            }
        }
        if (!selected.isEmpty()) {
            base.put("spring.profiles.active", String.join(",", selected));
        }
        List<String> active = activeProfiles(base);
        Map<String, Map<String, String>> layers = new HashMap<>();
        for (ConfigFile file : files) {
            String profile = ConfigKeys.profile(file.path());
            if (!profile.isEmpty() && !active.isEmpty() && !active.contains(profile)) {
                continue;
            }
            Map<String, String> settings = new HashMap<>();
            for (List<ConfigProperty> document : file.documents()) {
                Match state = activation(document, active);
                if (state == Match.NO) {
                    continue;
                }
                for (ConfigProperty property : document) {
                    if (property.value() == null) {
                        continue;
                    }
                    String key = ConfigKeys.normalize(property.key());
                    if (state == Match.YES) {
                        settings.put(key, property.value());
                    } else if (!property.value().equals(settings.get(key))) {
                        settings.put(key, UNKNOWN);
                    }
                }
            }
            Map<String, String> layer = layers.computeIfAbsent(profile, ignored -> new HashMap<>());
            settings.forEach((key, value) -> layer.merge(key, value, SpringConditions::agree));
        }
        Map<String, String> effective = layers.getOrDefault("", new HashMap<>());
        if (active.isEmpty()) {
            layers.forEach((profile, values) -> {
                if (!profile.isEmpty()) {
                    values.forEach((key, value) ->
                            effective.computeIfPresent(key, (name, previous) -> agree(previous, value)));
                }
            });
        } else {
            for (String profile : active) {
                effective.putAll(layers.getOrDefault(profile, Map.of()));
            }
        }
        if (!selected.isEmpty()) {
            effective.put(ConfigKeys.normalize("spring.profiles.active"), String.join(",", selected));
        }
        return new SpringConditions(effective, active);
    }

    public static List<String> activators(List<ConfigProperty> document) {
        List<String> result = new ArrayList<>();
        for (ConfigProperty property : document) {
            String key = ConfigKeys.normalize(property.key());
            if (key.equals("spring.config.activate.onprofile") || key.startsWith("spring.config.activate.onprofile[")
                    || key.equals("spring.profiles") || key.startsWith("spring.profiles[")) {
                result.addAll(Arrays.asList(Objects.toString(property.value(), "").split(",")));
            }
        }
        return result;
    }

    public static Match activation(List<ConfigProperty> document, List<String> active) {
        List<String> conditions = activators(document);
        boolean cloud = document.stream().anyMatch(property ->
                ConfigKeys.normalize(property.key()).equals("spring.config.activate.oncloudplatform"));
        if (!conditions.isEmpty()) {
            if (active.isEmpty() || conditions.stream().anyMatch(value -> value.contains("$"))) {
                return Match.UNKNOWN;
            }
            try {
                if (!Profiles.of(conditions.toArray(String[]::new)).matches(active::contains)) {
                    return Match.NO;
                }
            } catch (IllegalArgumentException ex) {
                return Match.UNKNOWN;
            }
        }
        return cloud ? Match.UNKNOWN : Match.YES;
    }

    public boolean explicitProfiles() {
        return !profiles.isEmpty();
    }

    public Optional<String> rawSetting(String key) {
        return Optional.ofNullable(values.get(ConfigKeys.normalize(key))).filter(value -> !value.equals(UNKNOWN));
    }

    public boolean hasSetting(String key) {
        String normalized = ConfigKeys.normalize(key);
        return values.containsKey(normalized) || values.containsKey(normalized + "[0]");
    }

    public static String agree(String first, String second) {
        return first.equals(second) ? first : UNKNOWN;
    }

    public Optional<String> setting(String key) {
        Set<String> seen = new HashSet<>();
        String current = key;
        while (seen.size() < 24 && seen.add(current)) {
            String value = rawSetting(current).orElse(null);
            if (value == null || !value.contains("$")) {
                return Optional.ofNullable(value);
            }
            if (!value.startsWith("${") || !value.endsWith("}") || value.contains(":")) {
                break;
            }
            current = value.substring(2, value.length() - 1);
        }
        return Optional.empty();
    }

    public static List<String> activeProfiles(Map<String, String> common) {
        List<String> active = profileList(common, "spring.profiles.active");
        if (active.isEmpty()) {
            return List.of();
        }
        Deque<String> pending = new ArrayDeque<>(profileList(common, "spring.profiles.include"));
        pending.addAll(active);
        Set<String> resolved = new LinkedHashSet<>();
        while (!pending.isEmpty()) {
            String profile = pending.removeFirst();
            if (!profile.matches("[a-zA-Z0-9_.-]+")) {
                return List.of();
            }
            if (resolved.add(profile)) {
                List<String> members = profileList(common, "spring.profiles.group." + profile);
                for (String member : members.reversed()) {
                    pending.addFirst(member);
                }
            }
        }
        return List.copyOf(resolved);
    }

    public static List<String> profileList(Map<String, String> common, String key) {
        String list = common.get(key);
        if (list != null) {
            return Arrays.stream(list.split(",")).map(String::trim).toList();
        }
        List<String> names = new ArrayList<>();
        for (int i = 0; common.containsKey(key + "[" + i + "]"); i++) {
            names.add(common.get(key + "[" + i + "]").trim());
        }
        return names;
    }

    public static void install(List<ScanContext> parts) {
        install(parts, SpringEnvironments.AUTOMATIC);
    }

    public static void install(List<ScanContext> parts, SpringEnvironments environments) {
        Map<CompilationUnit, SpringConditions> owners = new IdentityHashMap<>();
        for (ScanContext part : parts) {
            SpringConditions conditions = environments.install(part);
            part.sources().forEach(file -> owners.merge(file.unit(), conditions, (a, b) -> EMPTY));
        }
        owners.forEach((unit, conditions) -> unit.setData(KEY, conditions));
    }

    public static SpringConditions forNode(Node node) {
        return node.findCompilationUnit()
                .filter(u -> u.containsData(KEY))
                .map(u -> u.getData(KEY))
                .orElse(EMPTY);
    }

    public Match match(NodeWithAnnotations<?> bean) {
        boolean unknown = false;
        for (AnnotationExpr annotation : bean.getAnnotations()) {
            Match result = matchAnnotation(annotation);
            if (result == Match.NO) {
                return Match.NO;
            }
            unknown |= result == Match.UNKNOWN;
            for (AnnotationExpr meta : ProjectDeclarations.of(annotation).metaAnnotations(annotation)) {
                Match condition = matchAnnotation(meta);
                if (condition == Match.NO) {
                    return Match.NO;
                }
                unknown |= condition == Match.UNKNOWN;
            }
        }
        return unknown ? Match.UNKNOWN : Match.YES;
    }

    public Match matchAnnotation(AnnotationExpr annotation) {
        String name = annotation.getName().getIdentifier();
        return switch (name) {
            case "Profile" -> AnnotationOrigin.matches(annotation, "org.springframework.context.annotation")
                    ? profile(annotation) : Match.YES;
            case "ConditionalOnProperty", "ConditionalOnBooleanProperty" -> AnnotationOrigin.matches(annotation,
                    "org.springframework.boot.autoconfigure.condition") ? property(annotation) : Match.YES;
            default -> name.startsWith("Conditional") ? Match.UNKNOWN : Match.YES;
        };
    }

    public static List<String> values(AnnotationExpr a, String... names) {
        List<String> result = new ArrayList<>();
        for (Expression value : AnnotationValues.expressions(a, Set.of(names))) {
            if (!value.isStringLiteralExpr()) {
                return List.of();
            }
            result.add(value.asStringLiteralExpr().asString());
        }
        return result;
    }

    private Match profile(AnnotationExpr annotation) {
        List<String> expressions = values(annotation, "value");
        if (profiles.isEmpty() || expressions.isEmpty() || expressions.stream().anyMatch(e -> e.contains("$"))) {
            return Match.UNKNOWN;
        }
        try {
            return Profiles.of(expressions.toArray(String[]::new)).matches(profiles::contains) ? Match.YES : Match.NO;
        } catch (IllegalArgumentException ex) {
            return Match.UNKNOWN;
        }
    }

    private Match property(AnnotationExpr annotation) {
        List<String> names = values(annotation, "name", "value");
        if (names.isEmpty()) {
            return Match.UNKNOWN;
        }
        boolean booleanCondition = annotation.getName().getIdentifier().equals("ConditionalOnBooleanProperty");
        Expression required = Queries.member(annotation, "havingValue").orElse(null);
        if (Queries.member(annotation, "prefix").filter(value -> !value.isStringLiteralExpr()).isPresent()
                || required != null && !(booleanCondition ? required.isBooleanLiteralExpr() : required.isStringLiteralExpr())) {
            return Match.UNKNOWN;
        }
        String prefix = values(annotation, "prefix").stream().findFirst().orElse("").trim();
        if (!prefix.isEmpty() && !prefix.endsWith(".")) {
            prefix += ".";
        }
        String expected;
        if (booleanCondition) {
            expected = required == null ? "true" : Boolean.toString(required.asBooleanLiteralExpr().getValue());
        } else {
            expected = values(annotation, "havingValue").stream().findFirst().orElse("");
        }
        if (expected.contains("$")) {
            return Match.UNKNOWN;
        }
        boolean unknown = false;
        for (String name : names) {
            String actual = setting(prefix + name).orElse(null);
            if (actual == null || actual.contains("$")) {
                unknown = true;
                continue;
            }
            if (expected.isEmpty() ? "false".equalsIgnoreCase(actual) : !expected.equalsIgnoreCase(actual)) {
                return Match.NO;
            }
        }
        return unknown ? Match.UNKNOWN : Match.YES;
    }
}
