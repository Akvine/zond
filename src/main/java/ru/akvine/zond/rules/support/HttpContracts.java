package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.AnnotationExpr;
import java.util.*;

/** Обе стороны известны из проекта. Сопоставляются только однозначные маршруты. */
public final class HttpContracts {
    public record Route(Review scan, String service, MethodDeclaration method, String verb, String path,
                        Set<String> required, Set<String> sent) {}

    private static final Set<String> CONTROLLERS = Set.of("Controller", "RestController");

    private HttpContracts() {}

    public static void inspect(Review scan) {
        inspect(List.of(scan));
    }

    public static void inspect(List<Review> reviews) {
        Map<String, List<Route>> servers = new HashMap<>();
        Map<String, Integer> applications = new HashMap<>();
        List<Route> clients = new ArrayList<>();
        for (Review scan : reviews) {
            String service = SpringConditions.of(scan.context()).setting("spring.application.name")
                    .orElse("").toLowerCase(Locale.ROOT);
            if (!service.isBlank()) {
                applications.merge(service, 1, Integer::sum);
            }
            collect(scan, service, servers, clients);
        }
        compare(servers, clients, applications);
    }

    public static void collect(Review scan, String service, Map<String, List<Route>> servers, List<Route> clients) {
        SpringConditions conditions = SpringConditions.of(scan.context());
        for (ClassOrInterfaceDeclaration owner : scan.classes().all()) {
            boolean client = owner.isInterface() && Annotations.has(owner, "FeignClient");
            if (!client && !Annotations.hasAny(owner, CONTROLLERS)
                    || conditions.match(owner) == SpringConditions.Match.NO) {
                continue;
            }
            String target = service;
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
                target = resolve(name, conditions).toLowerCase(Locale.ROOT);
                if (target.isBlank() || target.contains("$")) {
                    continue;
                }
                bases = List.of(resolve(annotation(owner, "FeignClient", "path"), conditions));
            } else if (mapping.isPresent()) {
                if (Mappings.hasUnknownPath(mapping.get())) {
                    continue;
                }
                bases = Mappings.paths(mapping.get());
            }
            if (!client) {
                String prefix = conditions.setting("server.servlet.context-path").orElse("")
                        + "/" + conditions.setting("spring.mvc.servlet.path").orElse("");
                bases = bases.stream().map(base -> prefix + "/" + base).toList();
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
                    AnnotationExpr param = Annotations.find(p, Set.of("RequestParam", "RequestHeader")).orElse(null);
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
                    if (param.getName().getIdentifier().equals("RequestHeader")) {
                        key = "header " + key.toLowerCase(Locale.ROOT);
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
                        if (full.contains("?") || full.contains("$") || full.contains("*") || full.contains(":") || full.equals("/")) {
                            continue;
                        }
                        HttpContracts.Route route = new Route(scan, target, m, verb, full, required, sent);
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
    }

    public static String resolve(String text, SpringConditions conditions) {
        if (text.startsWith("${") && text.endsWith("}")) {
            return conditions.setting(text.substring(2, text.length() - 1)).orElse(text);
        }
        return text;
    }

    public static boolean configuredHeader(Route client, String key) {
        if (!key.startsWith("header ")) {
            return false;
        }
        String header = key.substring("header ".length());
        if (Set.of("content-type", "accept", "content-length", "host").contains(header)) {
            return true;
        }
        SpringConditions settings = SpringConditions.of(client.scan.context());
        String contextId = client.method.findAncestor(ClassOrInterfaceDeclaration.class)
                .map(type -> annotation(type, "FeignClient", "contextId")).orElse("");
        for (String id : List.of(client.service, contextId, "default")) {
            for (String prefix : List.of("spring.cloud.openfeign.client.config.", "feign.client.config.")) {
                if (!id.isBlank() && settings.hasSetting(prefix + id + ".defaultRequestHeaders." + header)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static void compare(Map<String, List<Route>> servers, List<Route> clients, Map<String, Integer> applications) {
        for (Route client : clients) {
            Review scan = client.scan;
            int matches = applications.getOrDefault(client.service, 0);
            if (matches > 1) {
                continue;
            }
            List<Route> candidates = servers.getOrDefault(client.path, List.of()).stream()
                    .filter(server -> matches == 1 ? server.service.equals(client.service)
                            : server.scan == scan && server.service.isEmpty())
                    .toList();
            if (candidates.size() > 1) {
                candidates = candidates.stream().filter(server -> server.verb.equals(client.verb)).toList();
            }
            if (candidates.size() != 1) {
                continue;
            }
            HttpContracts.Route server = candidates.getFirst();
            TreeSet<String> missing = new TreeSet<>(server.required);
            missing.removeAll(client.sent);
            missing.removeIf(key -> configuredHeader(client, key));
            String detail;
            if (!client.verb.equals(server.verb)) {
                detail = client.path + " ожидает " + server.verb + ", клиент отправляет " + client.verb;
            } else if (!missing.isEmpty()) {
                detail = client.path + " требует отсутствующие у клиента параметры " + String.join(", ", missing);
            } else {
                Optional<String> mismatch = HttpPayloads.mismatch(client, server);
                if (mismatch.isEmpty()) {
                    continue;
                }
                detail = client.path + " " + mismatch.get();
            }
            if (scan.explainPaths()) {
                scan.report(
                        client.method,
                        detail,
                        List.of(
                                server.scan.step(server.method, "контракт обработчика", 0),
                                scan.step(client.method, "контракт Feign", 0)));
            } else {
                scan.report(client.method, detail);
            }
        }
    }
}
