package ru.akvine.zond.parsers;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Интерполяция без чтения системных свойств, переменных окружения и исполнения сборки. */
public final class MavenExpressions {
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^{}]+)}");
    private static final int MAX_PASSES = 32;
    private static final int MAX_LENGTH = 32_768;

    private MavenExpressions() {
    }

    public static void addProperties(XmlElement source, Map<String, String> target) {
        source.child("properties").ifPresent(block -> block.children()
                .forEach(property -> target.put(property.name(), property.text())));
    }

    /** Профили по умолчанию учитываем только при отсутствии конкурирующей условной активации. */
    public static List<XmlElement> activeDefaults(XmlElement project) {
        List<XmlElement> profiles = project.child("profiles").map(block -> block.children("profile")).orElse(List.of());
        List<XmlElement> result = new ArrayList<>();
        for (XmlElement profile : profiles) {
            XmlElement activation = profile.child("activation").orElse(null);
            if (activation == null) {
                continue;
            }
            if (activation.children().stream().anyMatch(node -> !node.name().equals("activeByDefault"))) {
                return List.of();
            }
            if (activation.childText("activeByDefault").equalsIgnoreCase("true")) {
                result.add(profile);
            }
        }
        return result;
    }

    public static boolean unresolved(String value) {
        return value.contains("${") && VARIABLE.matcher(value).find();
    }

    public static String resolve(String value, Map<String, String> properties) {
        String current = value;
        for (int pass = 0; pass < MAX_PASSES && current.contains("${"); pass++) {
            if (current.length() > MAX_LENGTH) {
                return value;
            }
            Matcher variable = VARIABLE.matcher(current);
            StringBuilder result = new StringBuilder();
            int start = 0;
            while (variable.find()) {
                String replacement = properties.get(variable.group(1));
                if (replacement != null) {
                    if (replacement.length() > MAX_LENGTH - result.length() - (variable.start() - start)) {
                        return value;
                    }
                    result.append(current, start, variable.start()).append(replacement);
                    start = variable.end();
                }
            }
            if (start == 0) {
                break;
            }
            if (current.length() - start > MAX_LENGTH - result.length()) {
                return value;
            }
            result.append(current, start, current.length());
            if (current.contentEquals(result)) {
                break;
            }
            current = result.toString();
        }
        return current;
    }

    /** Итеративный обход, чтобы длинная цепочка свойств не расходовала стек вызовов. */
    public static Optional<List<String>> cycle(Map<String, String> values) {
        Map<String, Integer> active = new HashMap<>();
        Set<String> finished = new HashSet<>();
        List<String> path = new ArrayList<>();
        Deque<Matcher> pending = new ArrayDeque<>();
        for (String root : values.keySet()) {
            if (finished.contains(root) || !values.get(root).contains("${")) {
                continue;
            }
            active.put(root, 0);
            path.add(root);
            pending.push(VARIABLE.matcher(values.get(root)));
            while (!pending.isEmpty()) {
                Matcher current = pending.peek();
                if (!current.find()) {
                    String done = path.removeLast();
                    active.remove(done);
                    finished.add(done);
                    pending.pop();
                    continue;
                }
                String next = current.group(1);
                if (!values.containsKey(next) || finished.contains(next)) {
                    continue;
                }
                Integer first = active.putIfAbsent(next, path.size());
                if (first != null) {
                    return Optional.of(List.copyOf(path.subList(first, path.size())));
                }
                path.add(next);
                pending.push(VARIABLE.matcher(values.get(next)));
            }
        }
        return Optional.empty();
    }
}
