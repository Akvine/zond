package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Spring Data передаёт в SpEL все аргументы метода, а в нумерованные параметры JPQL только связываемые. */
public record QueryMethodArguments(int size, List<Integer> positions, List<String> javaNames) {
    private static final Set<String> CONTEXT_NAMES = Set.of("this", "root", "entityName", "principal",
            "authentication", "security", "pageable", "pageRequest", "sort", "limit", "scrollPosition",
            "offsetScrollPosition", "keysetScrollPosition", "class");

    public static QueryMethodArguments of(MethodDeclaration method, List<Parameter> bindable) {
        List<Integer> positions = new ArrayList<>();
        List<String> names = new ArrayList<>();
        int index = 0;
        for (Parameter parameter : method.getParameters()) {
            if (names.size() < bindable.size() && bindable.get(names.size()) == parameter) {
                positions.add(index);
                names.add(parameter.getNameAsString());
            }
            index++;
        }
        return new QueryMethodArguments(index, List.copyOf(positions), List.copyOf(names));
    }

    public boolean checkBindings(QueryExpressionReferences references, Map<String, Integer> byName, boolean namesKnown,
                      Set<Integer> used, Set<String> problems) {
        boolean invalid = false;
        byName.forEach((name, index) -> {
            if (!references.complete() || references.references(name, positions.get(index))) {
                used.add(index);
            }
        });
        for (int position : references.requiredPositions()) {
            if (position < 0 || position >= size) {
                invalid = true;
                problems.add("индекс [" + position + "] в SpEL выходит за границы аргументов метода"
                        + " (всего " + size + ", нумерация с нуля, включая служебные параметры)");
            }
        }
        if (!namesKnown) {
            return invalid;
        }
        for (String name : references.names()) {
            if (byName.containsKey(name) || CONTEXT_NAMES.contains(name)) {
                continue;
            }
            String matching = similarName(name, byName);
            if (matching != null) {
                used.add(byName.get(matching));
                problems.add("переменная SpEL '#" + name + "' не связана с параметром метода."
                        + " Проверьте имя '#" + matching + "' и аннотацию @Param");
            }
        }
        return invalid;
    }

    public String similarName(String name, Map<String, Integer> byName) {
        // Расширения контекста могут добавлять свои переменные. Требуем явного конфликта или близкого имени.
        String similar = null;
        boolean ambiguous = false;
        for (Map.Entry<String, Integer> entry : byName.entrySet()) {
            String key = entry.getKey();
            if (javaNames.get(entry.getValue()).equals(name) || name.equalsIgnoreCase(key)) {
                return key;
            }
            if (name.length() >= 4 && key.length() >= 4 && ParameterSpelling.oneEdit(name, key)) {
                ambiguous |= similar != null;
                similar = key;
            }
        }
        return ambiguous ? null : similar;
    }
}
