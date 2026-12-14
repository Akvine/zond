package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.AnnotationExpr;
import java.util.*;

/** Обе стороны известны из проекта. Сопоставляются только однозначные маршруты. */
final class HttpContracts {
    private record Route(MethodDeclaration method, String verb, String path, Set<String> required, Set<String> sent) {}

    private static final Set<String> CONTROLLERS = Set.of("Controller", "RestController");

    private HttpContracts() {}

    public static void inspect(Review scan) {
        Map<String, List<Route>> servers = new HashMap<>();
        List<Route> clients = new ArrayList<>();
        SpringConditions conditions = SpringConditions.of(scan.context());
        Optional<String> service = scan.setting("spring.application.name");
        for (ClassOrInterfaceDeclaration owner : scan.classes().all()) {
            boolean client = owner.isInterface() && Annotations.has(owner, "FeignClient");
            if (!client && !Annotations.hasAny(owner, CONTROLLERS)
                    || conditions.match(owner) == SpringConditions.Match.NO) {
                continue;
            }
            List<String> bases = List.of("");
            Optional<AnnotationExpr> mapping = Mappings.find(owner);
            if (client) {
                if (!annotation(owner, "FeignClient", "url").isBlank()) {
                    continue;
                }
                String name = annotation(owner, "FeignClient", "name");
                if (name.isBlank()) {
                    name = annotation(owner, "FeignClient", "value");
                }
                if (service.isPresent() && !service.get().equalsIgnoreCase(name)) {
                    continue;
                }
                bases = List.of(annotation(owner, "FeignClient", "path"));
            } else if (mapping.isPresent()) {
                if (Mappings.hasUnknownPath(mapping.get())) {
                    continue;
                }
                bases = Mappings.paths(mapping.get());
            }
            for (MethodDeclaration m : owner.getMethods()) {
                AnnotationExpr a = Mappings.find(m).orElse(null);
                if (a == null
                        || Mappings.hasUnknownPath(a)
                        || Mappings.hasMember(a, Set.of("params", "headers"))
                        || conditions.match(m) == SpringConditions.Match.NO) {
                    continue;
                }
                String verb = Mappings.httpMethod(a);
                if (verb.isBlank()) {
                    continue;
                }
                Set<String> required = new TreeSet<>(), sent = new TreeSet<>();
                boolean opaque = false;
                for (Parameter p : m.getParameters()) {
                    if (Annotations.hasAny(p, Set.of("SpringQueryMap", "QueryMap", "ModelAttribute"))) {
                        opaque = true;
                    }
                    AnnotationExpr param = Annotations.find(p, "RequestParam").orElse(null);
                    if (param == null) {
                        continue;
                    }
                    if (p.getTypeAsString().contains("Map")) {
                        opaque = true;
                        continue;
                    }
                    String key = member(param, "name");
                    if (key.isEmpty()) {
                        key = member(param, "value");
                    }
                    if (key.isEmpty()) {
                        key = p.getNameAsString();
                    }
                    sent.add(key);
                    if (!"false".equals(member(param, "required"))
                            && Queries.member(param, "defaultValue").isEmpty()
                            && !p.getTypeAsString().startsWith("Optional")) {
                        required.add(key);
                    }
                }
                if (opaque) {
                    continue;
                }
                for (String base : bases) {
                    for (String path : Mappings.paths(a)) {
                        String full = ("/" + base + "/" + path)
                                .replaceAll("/{2,}", "/")
                                .replaceAll("\\{[\\w-]+}", "{}");
                        if (full.contains("$") || full.contains("*") || full.contains(":") || full.equals("/")) {
                            continue;
                        }
                        HttpContracts.Route route = new Route(m, verb, full, required, sent);
                        if (client) {
                            clients.add(route);
                        } else {
                            servers.computeIfAbsent(full, k -> new ArrayList<>())
                                    .add(route);
                        }
                    }
                }
            }
        }
        for (HttpContracts.Route client : clients) {
            List<HttpContracts.Route> candidates = servers.getOrDefault(client.path, List.of());
            if (candidates.size() != 1) {
                continue;
            }
            HttpContracts.Route server = candidates.getFirst();
            TreeSet<String> missing = new TreeSet<>(server.required);
            missing.removeAll(client.sent);
            String detail;
            if (!client.verb.equals(server.verb)) {
                detail = client.path + " ожидает " + server.verb + ", клиент отправляет " + client.verb;
            } else if (!missing.isEmpty()) {
                detail = client.path + " требует отсутствующие у клиента параметры " + String.join(", ", missing);
            } else {
                continue;
            }
            if (scan.explainPaths()) {
                scan.report(
                        client.method,
                        detail,
                        List.of(
                                scan.step(server.method, "контракт обработчика", 0),
                                scan.step(client.method, "контракт Feign", 0)));
            } else {
                scan.report(client.method, detail);
            }
        }
    }
}
