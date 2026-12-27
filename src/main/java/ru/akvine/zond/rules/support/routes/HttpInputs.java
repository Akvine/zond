package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.routes.RouteConditions.Predicate;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** Разделяет заголовки и параметры строки запроса. Для каждого известны наличие и, при возможности, значение. */
public final class HttpInputs {
    private static final Set<String> REQUEST = Set.of("RequestParam", "RequestHeader");
    private static final Set<String> MAPS = Set.of("Map", "MultiValueMap", "HashMap", "LinkedHashMap",
            "TreeMap", "SortedMap", "HttpHeaders", "LinkedMultiValueMap");

    public record Key(boolean header, String name) {
        public static Key of(boolean header, String name) {
            return new Key(header, header ? name.toLowerCase(Locale.ROOT) : name);
        }

        public String description() {
            return header ? "header " + name : name;
        }
    }

    private final Map<Key, String> fixed = new HashMap<>();
    private final Map<Key, Set<Predicate>> required = new LinkedHashMap<>();
    private final Set<Key> arguments = new HashSet<>();
    private boolean openHeaders;
    private boolean openQuery;

    private HttpInputs() {
    }

    public static HttpInputs read(MethodDeclaration method, ProjectClasses classes, RouteConditions conditions,
                                  boolean client, String query) {
        HttpInputs inputs = new HttpInputs();
        for (Parameter parameter : method.getParameters()) {
            inputs.argument(parameter, classes, client);
        }
        inputs.conditions(conditions.params(), client, false);
        inputs.conditions(conditions.headers(), client, true);
        if (client && !query.isEmpty()) {
            for (String part : query.split("&")) {
                int equals = part.indexOf('=');
                String name = equals < 0 ? part : part.substring(0, equals);
                if (name.contains("%") || name.contains("{")) {
                    inputs.openQuery = true;
                    continue;
                }
                inputs.value(Key.of(false, name), equals < 0 ? null : part.substring(equals + 1));
            }
        }
        return inputs;
    }

    public Optional<String> mismatch(HttpInputs sent, FeignSettings settings) {
        TreeSet<String> missing = new TreeSet<>();
        for (Map.Entry<Key, Set<Predicate>> entry : required.entrySet()) {
            Key key = entry.getKey();
            String value = sent.fixed.get(key);
            boolean supplied = value != null || sent.arguments.contains(key);
            if (!supplied && (sent.open(key) || settings.provides(key.header(), key.name()))) {
                continue;
            }
            for (Predicate condition : entry.getValue()) {
                if (!supplied && !condition.negated()) {
                    missing.add(key.description());
                }
                if (value != null && condition.conflicts(new Predicate(key.name(), value, false))) {
                    return Optional.of("не допускает заданное клиентом значение параметра " + key.description());
                }
            }
        }
        return missing.isEmpty() ? Optional.empty()
                : Optional.of("требует отсутствующие у клиента параметры " + String.join(", ", missing));
    }

    private void argument(Parameter parameter, ProjectClasses classes, boolean client) {
        if (client && (Annotations.hasAny(parameter, Set.of("SpringQueryMap", "QueryMap", "ModelAttribute"))
                || LocalTypes.typeName(parameter.getType()).equals("Pageable"))) {
            openQuery = true;
        }
        AnnotationExpr annotation = Annotations.find(parameter, REQUEST).filter(RouteParameter::spring).orElse(null);
        if (annotation == null) {
            return;
        }
        boolean header = annotation.getName().getIdentifier().equals("RequestHeader");
        boolean map = MAPS.contains(LocalTypes.typeName(parameter.getType()));
        Optional<String> name = RouteParameter.name(parameter, annotation, classes);
        if (client) {
            if (name.isEmpty() || map) {
                if (header) {
                    openHeaders = true;
                } else {
                    openQuery = true;
                }
            } else {
                arguments.add(Key.of(header, name.get()));
            }
        } else if (name.isPresent() && RouteParameter.required(parameter, annotation)
                && Queries.member(annotation, "defaultValue").isEmpty()
                && (!map || Queries.member(annotation, "name").isPresent()
                || Queries.member(annotation, "value").isPresent() || annotation.isSingleMemberAnnotationExpr())) {
            Key key = Key.of(header, name.get());
            require(key, new Predicate(key.name(), null, false));
        }
    }

    private void conditions(Set<String> values, boolean client, boolean header) {
        for (String expression : values) {
            Predicate condition = Predicate.parse(expression);
            Key key = Key.of(header, condition.name());
            if (!client) {
                require(key, condition);
            } else if (!condition.negated() && (!header || condition.exact())) {
                value(key, condition.value());
            }
        }
    }

    private void value(Key key, String literal) {
        if (literal == null || literal.indexOf('{') >= 0 || literal.indexOf('%') >= 0
                || arguments.contains(key) || fixed.containsKey(key)) {
            arguments.add(key);
            fixed.remove(key);
        } else {
            fixed.put(key, literal);
        }
    }

    private void require(Key key, Predicate condition) {
        required.computeIfAbsent(key, ignored -> new HashSet<>()).add(condition);
    }

    private boolean open(Key key) {
        return key.header() ? openHeaders : openQuery;
    }
}
