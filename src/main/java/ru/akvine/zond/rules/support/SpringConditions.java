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
        Map<String, String> common = new HashMap<>();
        Map<String, Map<String, String>> overrides = new HashMap<>();
        for (ConfigFile file : context.configFiles()) {
            String profile = ConfigKeys.profile(file.path());
            if (TestPaths.isTest(file.path())
                    || profile.isEmpty() && file.isNonProduction()
                    || !file.profileLines().isEmpty()
                    || file.find("spring.config.activate.on-profile").isPresent()) {
                continue;
            }
            Map<String, String> settings = profile.isEmpty()
                    ? common : overrides.computeIfAbsent(profile, ignored -> new HashMap<>());
            for (ConfigProperty property : file.properties()) {
                if (property.value() != null) {
                    settings.merge(property.key(), property.value(), SpringConditions::agree);
                }
            }
        }
        List<String> active = activeProfiles(common);
        if (active.isEmpty()) {
            // Профиль выбирается извне. Профильный файл сам по себе не доказывает наличие
            // свойства. Противоречащие основному файлу значения остаются неизвестными.
            for (Map<String, String> settings : overrides.values()) {
                settings.forEach((key, value) ->
                        common.computeIfPresent(key, (name, previous) -> agree(previous, value)));
            }
        } else {
            for (String profile : active) {
                common.putAll(overrides.getOrDefault(profile, Map.of()));
            }
        }
        return new SpringConditions(common, active);
    }

    public static String agree(String first, String second) {
        return first.equals(second) ? first : UNKNOWN;
    }

    public Optional<String> setting(String key) {
        return Optional.ofNullable(values.get(key)).filter(value -> !value.contains("$"));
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
        Map<CompilationUnit, SpringConditions> owners = new IdentityHashMap<>();
        for (ScanContext part : parts) {
            SpringConditions conditions = of(part);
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
            String actual = values.get(prefix + name);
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
