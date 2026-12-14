package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import java.util.*;
import org.springframework.core.env.Profiles;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;

/** Условия конкретной части проекта. Неопределённая настройка не устраняет кандидата. */
public final class SpringConditions {
    public enum Match {
        YES,
        NO,
        UNKNOWN
    }

    private static final DataKey<SpringConditions> KEY = new DataKey<>() {};
    private static final SpringConditions EMPTY = new SpringConditions(Map.of());
    private final Map<String, String> values;
    private final Set<String> profiles = new HashSet<>();

    private SpringConditions(Map<String, String> values) {
        this.values = values;
        String active = values.get("spring.profiles.active");
        if (active == null
                || !active.matches("[a-zA-Z0-9_,. -]+")
                || values.containsKey("spring.profiles.include")
                || values.keySet().stream().anyMatch(k -> k.startsWith("spring.profiles.group."))) {
            return;
        }
        for (String part : active.split(",")) {
            if (!part.isBlank()) {
                profiles.add(part.trim());
            }
        }
    }

    public static SpringConditions of(ScanContext context) {
        Map<String, String> values = new HashMap<>();
        for (ConfigFile file : context.configFiles()) {
            if (file.isNonProduction()
                    || !file.profileLines().isEmpty()
                    || file.find("spring.config.activate.on-profile").isPresent()) {
                continue;
            }
            for (ConfigProperty p : file.productionProperties()) {
                if (p.value() != null) {
                    values.merge(p.key(), p.value(), (l, r) -> l.equals(r) ? l : "${ambiguous}");
                }
            }
        }
        return new SpringConditions(values);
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
            String name = annotation.getName().getIdentifier();
            Match result =
                    switch (name) {
                        case "Profile" -> profile(annotation);
                        case "ConditionalOnProperty" -> property(annotation);
                        default -> name.startsWith("Conditional") ? Match.UNKNOWN : Match.YES;
                    };
            if (result == Match.NO) {
                return Match.NO;
            }
            if (result == Match.UNKNOWN) {
                unknown = true;
            }
        }
        return unknown ? Match.UNKNOWN : Match.YES;
    }

    private List<String> values(AnnotationExpr a, String... names) {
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
        if (annotation.isNormalAnnotationExpr()
                && annotation.asNormalAnnotationExpr().getPairs().stream()
                        .anyMatch(pair -> Set.of("prefix", "havingValue").contains(pair.getNameAsString())
                                && !pair.getValue().isStringLiteralExpr())) {
            return Match.UNKNOWN;
        }
        String prefix = values(annotation, "prefix").stream().findFirst().orElse("");
        if (!prefix.isEmpty() && !prefix.endsWith(".")) {
            prefix += ".";
        }
        String expected = values(annotation, "havingValue").stream().findFirst().orElse("");
        if (expected.contains("$")) {
            return Match.UNKNOWN;
        }
        for (String name : names) {
            String actual = values.get(prefix + name);
            if (actual == null || actual.contains("$")) {
                return Match.UNKNOWN;
            }
            if (expected.isEmpty() ? "false".equalsIgnoreCase(actual) : !expected.equalsIgnoreCase(actual)) {
                return Match.NO;
            }
        }
        return Match.YES;
    }
}
