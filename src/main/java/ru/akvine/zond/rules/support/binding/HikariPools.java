package ru.akvine.zond.rules.support.binding;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public record HikariPools(List<Pool> pools) {
    private static final String DEFAULT = "spring.datasource.hikari.";
    private static final Set<String> TYPES = Set.of("HikariConfig", "HikariDataSource", "HikariConfigMXBean");
    private static final Map<String, String> SETTERS = Map.of(
            "setMaximumPoolSize", "maximumPoolSize", "setMinimumIdle", "minimumIdle",
            "setConnectionTimeout", "connectionTimeout", "setValidationTimeout", "validationTimeout",
            "setIdleTimeout", "idleTimeout", "setMaxLifetime", "maxLifetime",
            "setKeepaliveTime", "keepaliveTime", "setLeakDetectionThreshold", "leakDetectionThreshold");
    private static final String[] NAMES = SETTERS.keySet().toArray(String[]::new);

    public record Setting(String name, long value, ProfileSettings.Value property, MethodCallExpr call,
            boolean explicit) {
        public void report(Review scan, String detail) {
            if (property == null) {
                scan.report(call, name + ". " + detail);
            } else {
                property.report(scan, detail);
            }
        }
    }

    public record Pool(Map<String, Setting> settings, List<Setting> assignments) {
        public Optional<Setting> get(String name) {
            return Optional.ofNullable(settings.get(name));
        }

        public void report(Review scan, Setting primary, String message, String... otherKeys) {
            if (primary.explicit()) {
                primary.report(scan, message);
                return;
            }
            for (String key : otherKeys) {
                Setting other = settings.get(key);
                if (other != null && other.explicit()) {
                    other.report(scan, message);
                    return;
                }
            }
        }
    }

    public static List<Pool> of(Review scan) {
        return scan.context().indexes().module(HikariPools.class, () -> build(scan)).pools();
    }

    private static HikariPools build(Review scan) {
        List<Pool> result = new ArrayList<>();
        Set<String> prefixes = new LinkedHashSet<>();
        prefixes.add(DEFAULT);
        if (ProjectWords.hasAny(scan.context().sources(), TYPES)) {
            scan.methods().filter(method -> TYPES.contains(LocalTypes.typeName(method.getType())))
                    .filter(method -> !TestClasses.isInside(method))
                    .forEach(method -> addPrefix(method, scan, prefixes));
            addCode(scan, result);
        }
        for (ProfileSettings group : ProfileSettings.of(scan.context())) {
            for (String prefix : prefixes) {
                if (prefix.equals(DEFAULT) && group.get("spring.datasource.type")
                        .filter(type -> !type.raw().endsWith("HikariDataSource")).isPresent()) {
                    continue;
                }
                Map<String, Setting> settings = new LinkedHashMap<>();
                for (String name : SETTERS.values()) {
                    String key = prefix + name;
                    group.get(key).ifPresent(value -> {
                        try {
                            long number = Long.parseLong(value.raw());
                            settings.put(name, new Setting(name, number, value, null, group.explicit(key)));
                        } catch (NumberFormatException dynamic) {
                            // Конвертеры и плейсхолдеры могут изменить значение при запуске.
                        }
                    });
                }
                if (!settings.isEmpty()) {
                    result.add(new Pool(Map.copyOf(settings), settings.values().stream().filter(Setting::explicit).toList()));
                }
            }
        }
        return new HikariPools(List.copyOf(result));
    }

    private static void addPrefix(MethodDeclaration method, Review scan, Set<String> prefixes) {
        AnnotationExpr annotation = Annotations.find(method, "ConfigurationProperties")
                .filter(a -> AnnotationOrigin.matches(a, "org.springframework.boot.context.properties")).orElse(null);
        if (annotation == null) {
            return;
        }
        for (String name : AnnotationValues.keys(annotation, Set.of("prefix", "value"), scan.classes())) {
            if (!name.isBlank() && !name.startsWith("<")) {
                prefixes.add(name + ".");
            }
        }
    }

    private static void addCode(Review scan, List<Pool> result) {
        Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        scan.calls(NAMES).map(Evidence::method).flatMap(Optional::stream)
                .filter(seen::add).filter(method -> !TestClasses.isInside(method))
                .forEach(method -> collect(method, result));
    }

    private static void collect(MethodDeclaration method, List<Pool> result) {
        Map<Node, Map<String, Setting>> all = new IdentityHashMap<>();
        Map<Node, List<Setting>> assignments = new IdentityHashMap<>();
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            String name = SETTERS.get(call.getNameAsString());
            if (name == null || call.getArguments().size() != 1 || Nodes.isInNestedScope(call, method)
                    || ConstantValues.isUnreachable(call, method) || !TYPES.contains(Evidence.receiverType(call))) {
                continue;
            }
            Node owner = call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
            if (owner == null || ConstantValues.isReassigned(owner)) {
                continue;
            }
            Map<String, Setting> settings = all.computeIfAbsent(owner, ignored -> new LinkedHashMap<>());
            Long value = number(call.getArgument(0));
            if (value == null || Branches.isGuardedOnNormalPath(call, method)) {
                settings.remove(name);
                continue;
            }
            Setting setting = new Setting(name, value, null, call, true);
            settings.put(name, setting);
            assignments.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(setting);
        }
        assignments.forEach((owner, updates) -> result.add(new Pool(Map.copyOf(all.get(owner)), List.copyOf(updates))));
    }

    private static Long number(Expression value) {
        Object known = ConstantValues.evaluate(value).orElse(null);
        if (known instanceof Integer || known instanceof Long || known instanceof Short || known instanceof Byte) {
            return ((Number) known).longValue();
        }
        if (!(value instanceof MethodCallExpr convert) || !Evidence.named(convert, "toMillis")
                || !convert.getArguments().isEmpty()
                || !(convert.getScope().orElse(null) instanceof MethodCallExpr source)
                || !Evidence.receiver(source).equals("Duration") || source.getArguments().size() != 1) {
            return null;
        }
        Object amount = ConstantValues.evaluate(source.getArgument(0)).orElse(null);
        if (!(amount instanceof Number count)) {
            return null;
        }
        try {
            return switch (source.getNameAsString()) {
                case "ofSeconds" -> Math.multiplyExact(count.longValue(), 1000L);
                case "ofMinutes" -> Math.multiplyExact(count.longValue(), 60000L);
                case "ofMillis" -> count.longValue();
                default -> null;
            };
        } catch (ArithmeticException overflow) {
            return null;
        }
    }
}
