package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.rules.support.routes.FeignSettings;
import ru.akvine.zond.rules.support.routes.HttpInputs;
import ru.akvine.zond.rules.support.routes.RouteConditions;
import ru.akvine.zond.rules.support.routes.RoutePath;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** Обе стороны известны из проекта. Сравниваем только однозначные маршруты одного приложения. */
public final class HttpContracts {
    private static final Set<String> CONTROLLERS = Set.of("Controller", "RestController");
    private static final int MAX_ALTERNATIVES = 4096;

    public record Route(Review scan, MethodDeclaration method, String path, Set<String> verbs, HttpInputs inputs) {
        public boolean accepts(String method) {
            return verbs.isEmpty() || verbs.contains(method) || method.equals("HEAD") && verbs.contains("GET");
        }
    }

    public record Client(Route route, String verb, FeignSettings settings) {
    }

    private final Map<String, Review> applications = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
    private final List<Client> clients = new ArrayList<>();
    private final Map<Review, Map<String, List<Route>>> servers = new HashMap<>();

    private HttpContracts() {
    }

    public static void inspect(Review scan) {
        inspect(List.of(scan));
    }

    public static void inspect(List<Review> reviews) {
        HttpContracts contracts = new HttpContracts();
        reviews.forEach(contracts::clients);
        contracts.clients.forEach(contracts::compare);
    }

    private void clients(Review scan) {
        SpringConditions settings = SpringConditions.of(scan.context());
        String service = settings.setting("spring.application.name").orElse("").toLowerCase(Locale.ROOT);
        if (!service.isBlank() && applications.putIfAbsent(service, scan) != null) {
            ambiguous.add(service);
        }
        for (ClassOrInterfaceDeclaration owner : scan.classes().all()) {
            AnnotationExpr annotation = FeignSettings.declaration(owner).orElse(null);
            if (annotation == null || settings.match(owner) == SpringConditions.Match.NO || Mappings.find(owner).isPresent()) {
                continue;
            }
            FeignSettings client = FeignSettings.read(annotation, settings, scan.classes());
            if (!client.local()) {
                continue;
            }
            for (MethodDeclaration method : owner.getMethods()) {
                if (!method.isStatic() && !method.isDefault() && !method.isPrivate()) {
                    Mappings.find(method).ifPresent(mapping -> client(scan, client, method, mapping));
                }
            }
        }
    }

    private void client(Review scan, FeignSettings settings, MethodDeclaration method, AnnotationExpr mapping) {
        List<String> paths = Mappings.pathKeys(mapping, scan.classes());
        RouteConditions constraints = RouteConditions.of(mapping, scan.classes()).orElse(null);
        if (constraints == null || constraints.methods().size() > 1 || paths.size() != 1) {
            return;
        }
        String suffix = FeignSettings.resolve(paths.getFirst(), settings.settings());
        int separator = suffix.indexOf('?');
        String query = separator < 0 ? "" : suffix.substring(separator + 1);
        String path = path(settings.path(), separator < 0 ? suffix : suffix.substring(0, separator));
        if (path.isEmpty()) {
            return;
        }
        String verb = constraints.methods().stream().findFirst().orElse("GET");
        HttpInputs inputs = HttpInputs.read(method, scan.classes(), constraints, true, query);
        clients.add(new Client(new Route(scan, method, path, Set.of(verb), inputs), verb, settings));
    }

    private Map<String, List<Route>> handlers(Review scan) {
        SpringConditions settings = SpringConditions.of(scan.context());
        String prefix = RoutePath.join(settings.setting("server.servlet.context-path").orElse(""),
                settings.setting("spring.mvc.servlet.path").orElse(""));
        Map<String, List<Route>> results = new HashMap<>();
        for (ClassOrInterfaceDeclaration owner : scan.classes().all()) {
            if (!Annotations.hasAny(owner, CONTROLLERS) || settings.match(owner) == SpringConditions.Match.NO) {
                continue;
            }
            AnnotationExpr mapping = Mappings.find(owner).orElse(null);
            List<String> bases = mapping == null ? List.of("") : Mappings.pathKeys(mapping, scan.classes());
            RouteConditions shared = mapping == null ? RouteConditions.EMPTY
                    : RouteConditions.of(mapping, scan.classes()).orElse(null);
            if (shared == null) {
                continue;
            }
            for (MethodDeclaration method : owner.getMethods()) {
                AnnotationExpr action = Mappings.find(method).orElse(null);
                if (action == null || settings.match(method) == SpringConditions.Match.NO) {
                    continue;
                }
                List<String> suffixes = Mappings.pathKeys(action, scan.classes());
                RouteConditions local = RouteConditions.of(action, scan.classes()).orElse(null);
                if (local == null || (long) bases.size() * suffixes.size() > MAX_ALTERNATIVES) {
                    continue;
                }
                RouteConditions combined = shared.include(local);
                HttpInputs inputs = HttpInputs.read(method, scan.classes(), combined, false, "");
                for (String base : bases) {
                    String start = RoutePath.join(prefix, FeignSettings.resolve(base, settings));
                    for (String suffix : suffixes) {
                        String path = path(start, FeignSettings.resolve(suffix, settings));
                        if (!path.isEmpty()) {
                            results.computeIfAbsent(path, ignored -> new ArrayList<>())
                                    .add(new Route(scan, method, path, combined.methods(), inputs));
                        }
                    }
                }
            }
        }
        return results;
    }

    private String path(String prefix, String suffix) {
        String joined = RoutePath.join(prefix, suffix);
        if (Mappings.dynamic(joined) || joined.contains("?") || joined.contains("*") || joined.contains(":")) {
            return "";
        }
        RoutePath parsed = RoutePath.parse(joined);
        return parsed.problem().isEmpty() ? parsed.shape() : "";
    }

    private void compare(Client client) {
        String target = client.settings.service();
        if (ambiguous.contains(target)) {
            return;
        }
        Review scan = client.route.scan;
        Review app = applications.get(target);
        if (app == null) {
            if (client.settings.settings().hasSetting("spring.application.name")) {
                return;
            }
            app = scan;
        }
        List<Route> candidates = servers.computeIfAbsent(app, this::handlers)
                .getOrDefault(client.route.path, List.of());
        if (candidates.size() > 1) {
            candidates = candidates.stream().filter(server -> server.accepts(client.verb)).toList();
        }
        if (candidates.size() != 1) {
            return;
        }
        Route server = candidates.getFirst();
        Optional<String> mismatch = mismatch(client, server);
        if (mismatch.isEmpty()) {
            return;
        }
        String detail = client.route.path + " " + mismatch.get();
        if (scan.explainPaths()) {
            scan.report(client.route.method, detail, List.of(
                    server.scan.step(server.method, "контракт обработчика", 0),
                    scan.step(client.route.method, "контракт Feign", 0)));
        } else {
            scan.report(client.route.method, detail);
        }
    }

    private Optional<String> mismatch(Client client, Route server) {
        if (!server.accepts(client.verb)) {
            return Optional.of("ожидает " + String.join(", ", new TreeSet<>(server.verbs))
                    + ", клиент отправляет " + client.verb);
        }
        return server.inputs.mismatch(client.route.inputs, client.settings)
                .or(() -> HttpPayloads.mismatch(client.route, server));
    }
}
