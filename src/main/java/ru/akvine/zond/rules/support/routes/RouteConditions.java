package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Покрывает критерии, участвующие в выборе обработчика. Неизвестный параметр не превращается в пустой. */
public record RouteConditions(Set<String> methods, Set<String> params, Set<String> headers, Set<String> consumes,
                              Set<String> produces, String version) {
    public static final RouteConditions EMPTY = new RouteConditions(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), "");

    public static Optional<RouteConditions> of(AnnotationExpr annotation, ProjectClasses classes) {
        if (standard(annotation) && !AnnotationOrigin.matches(annotation, "org.springframework.web.bind.annotation")) {
            return Optional.empty();
        }
        Optional<Set<String>> params = strings(annotation, "params", classes);
        Optional<Set<String>> headers = strings(annotation, "headers", classes);
        Optional<Set<String>> consumes = strings(annotation, "consumes", classes);
        Optional<Set<String>> produces = strings(annotation, "produces", classes);
        Optional<Set<String>> version = strings(annotation, "version", classes);
        if (params.isEmpty() || headers.isEmpty() || consumes.isEmpty() || produces.isEmpty() || version.isEmpty()) {
            return Optional.empty();
        }
        Set<String> ordinary = new HashSet<>();
        Set<String> inputs = mediaTypes(consumes.get());
        Set<String> outputs = mediaTypes(produces.get());
        for (String header : headers.get()) {
            int separator = header.indexOf('=');
            String key = (separator < 0 ? header : header.substring(0, separator)).trim().toLowerCase(Locale.ROOT);
            String value = separator < 0 ? "" : header.substring(separator + 1).trim();
            boolean negated = key.endsWith("!");
            String name = negated ? key.substring(0, key.length() - 1) : key;
            if (separator >= 0 && (name.equals("accept") || name.equals("content-type"))) {
                Set<String> types = name.equals("accept") ? outputs : inputs;
                for (String item : value.split(",")) {
                    types.add((negated ? "!" : "") + media(item.trim()));
                }
            } else {
                ordinary.add(key + (separator < 0 ? "" : "=" + value));
            }
        }
        String api = version.get().stream().findFirst().orElse("");
        return Optional.of(new RouteConditions(Mappings.methods(annotation), params.get(), Set.copyOf(ordinary),
                Set.copyOf(inputs), Set.copyOf(outputs), api));
    }

    private static boolean standard(AnnotationExpr annotation) {
        return Set.of("RequestMapping", "GetMapping", "PutMapping", "PostMapping", "DeleteMapping", "PatchMapping")
                .contains(annotation.getName().getIdentifier());
    }

    private static Optional<Set<String>> strings(AnnotationExpr mapping, String member, ProjectClasses classes) {
        Set<String> result = new HashSet<>();
        for (Expression expression : Mappings.attributes(mapping, member)) {
            Optional<String> value = Mappings.literal(expression, classes)
                    .or(() -> standardMedia(expression));
            if (value.isEmpty() || value.get().contains("${") || value.get().contains("#{")) {
                return Optional.empty();
            }
            result.add(value.get());
        }
        return Optional.of(Set.copyOf(result));
    }

    private static Optional<String> standardMedia(Expression expression) {
        if (!LibrarySymbols.constantOwner(expression, "org.springframework.http.MediaType")) {
            return Optional.empty();
        }
        return Optional.ofNullable(switch (LibrarySymbols.constantName(expression)) {
            case "APPLICATION_JSON_VALUE" -> "application/json";
            case "APPLICATION_XML_VALUE" -> "application/xml";
            case "APPLICATION_PROBLEM_JSON_VALUE" -> "application/problem+json";
            case "APPLICATION_OCTET_STREAM_VALUE" -> "application/octet-stream";
            case "APPLICATION_FORM_URLENCODED_VALUE" -> "application/x-www-form-urlencoded";
            case "MULTIPART_FORM_DATA_VALUE" -> "multipart/form-data";
            case "TEXT_HTML_VALUE" -> "text/html";
            case "TEXT_PLAIN_VALUE" -> "text/plain";
            case "TEXT_EVENT_STREAM_VALUE" -> "text/event-stream";
            default -> null;
        });
    }

    private static Set<String> mediaTypes(Set<String> values) {
        Set<String> result = new HashSet<>();
        for (String value : values) {
            result.add(media(value));
        }
        return result;
    }

    private static String media(String value) {
        int split = value.indexOf(';');
        return split < 0 ? value.toLowerCase(Locale.ROOT)
                : value.substring(0, split).trim().toLowerCase(Locale.ROOT) + value.substring(split);
    }

    public RouteConditions include(RouteConditions method) {
        return new RouteConditions(merge(methods, method.methods), merge(params, method.params),
                merge(headers, method.headers), method.consumes.isEmpty() ? consumes : method.consumes,
                method.produces.isEmpty() ? produces : method.produces,
                method.version.isEmpty() ? version : method.version);
    }

    private Set<String> merge(Set<String> first, Set<String> second) {
        if (first.isEmpty()) {
            return second;
        }
        if (second.isEmpty()) {
            return first;
        }
        Set<String> result = new HashSet<>(first);
        result.addAll(second);
        return Set.copyOf(result);
    }

    public boolean samePriority(RouteConditions other) {
        return compatible(params, other.params) && compatible(headers, other.headers);
    }

    private static boolean compatible(Set<String> left, Set<String> right) {
        if (left.equals(right)) {
            return true;
        }
        if (left.size() != right.size() || left.size() > 64) {
            return false;
        }
        List<Predicate> first = left.stream().map(Predicate::parse).toList();
        List<Predicate> second = right.stream().map(Predicate::parse).toList();
        if (first.stream().filter(Predicate::exact).count() != second.stream().filter(Predicate::exact).count()) {
            return false;
        }
        for (Predicate a : first) {
            for (Predicate b : second) {
                if (a.conflicts(b)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Для параметров и заголовков Spring сначала сравнивает число условий, затем число точных равенств. */
    public record Predicate(String name, String value, boolean negated) {
        public static Predicate parse(String expression) {
            int split = expression.indexOf('=');
            if (split < 0) {
                boolean absent = expression.startsWith("!");
                return new Predicate(absent ? expression.substring(1) : expression, null, absent);
            }
            boolean different = split > 0 && expression.charAt(split - 1) == '!';
            return new Predicate(expression.substring(0, different ? split - 1 : split),
                    expression.substring(split + 1), different);
        }

        public boolean exact() {
            return !negated && value != null;
        }

        public boolean conflicts(Predicate other) {
            if (!name.equals(other.name) || negated && other.negated) {
                return false;
            }
            if (negated || other.negated) {
                Predicate negative = negated ? this : other;
                Predicate positive = negated ? other : this;
                return negative.value == null || negative.value.equals(positive.value);
            }
            return exact() && other.exact() && !value.equals(other.value);
        }
    }

    public RouteConditions normalized(boolean defaultVersionParser) {
        if (!defaultVersionParser || version.isBlank()) {
            return this;
        }
        return new RouteConditions(methods, params, headers, consumes, produces,
                ApiVersions.semantic(version, true).map(text ->
                        text.endsWith("+") ? text.substring(0, text.length() - 1) : text).orElse(version));
    }
}
