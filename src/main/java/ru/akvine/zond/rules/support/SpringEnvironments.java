package ru.akvine.zond.rules.support;

import ru.akvine.zond.models.ScanContext;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Один набор активных профилей для графа вызовов и независимые варианты проверки зависимостей. */
public record SpringEnvironments(List<String> active, List<List<String>> alternatives) {
    public static final SpringEnvironments AUTOMATIC = new SpringEnvironments(List.of(), List.of());
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_.-]+");

    public SpringEnvironments {
        active = List.copyOf(active);
        alternatives = alternatives.stream().map(List::copyOf).toList();
    }

    public record Model(String label, SpringConditions conditions) {
    }

    public record Models(List<Model> environments) {
        public Models {
            environments = List.copyOf(environments);
        }
    }

    public static SpringEnvironments parse(String main, String scenarios) {
        List<String> selected = main.isBlank() ? List.of() : names(main);
        Set<List<String>> alternatives = new LinkedHashSet<>();
        if (!scenarios.isBlank()) {
            for (String item : scenarios.split(";", -1)) {
                alternatives.add(names(item));
            }
        }
        alternatives.remove(selected);
        return new SpringEnvironments(selected, List.copyOf(alternatives));
    }

    public static List<String> names(String value) {
        Set<String> names = new LinkedHashSet<>();
        for (String part : value.split(",", -1)) {
            String name = part.strip();
            if (!NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Некорректное имя профиля Spring в настройках анализа.");
            }
            names.add(name);
        }
        return List.copyOf(names);
    }

    public SpringConditions install(ScanContext context) {
        SpringConditions primary = context.indexes().module(SpringConditions.class,
                () -> SpringConditions.resolve(context, active));
        if (!alternatives.isEmpty()) {
            context.indexes().module(Models.class, () -> {
                List<Model> models = new ArrayList<>();
                models.add(new Model(String.join(",", active), primary));
                for (List<String> selection : alternatives) {
                    models.add(new Model(String.join(",", selection), SpringConditions.resolve(context, selection)));
                }
                return new Models(models);
            });
        }
        return primary;
    }

    public static List<Model> models(ScanContext context) {
        return context.indexes().module(Models.class, () -> new Models(
                List.of(new Model("", SpringConditions.of(context))))).environments();
    }
}
