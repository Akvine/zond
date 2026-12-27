package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.rules.support.deployment.PodApplications.Settings;

import java.util.List;
import java.util.Optional;

/** Реальные URL групп Actuator зависят от того, выделен ли собственный сервер управления. */
public final class ActuatorPaths {
    private static final String WEB = "management.endpoints.web.";
    private static final String MANAGEMENT = "management.server.";
    private static final String HEALTH = "management.endpoint.health.";
    private static final String PROBES = HEALTH + "probes.";
    private static final String GROUPS = HEALTH + "group.";
    private static final String SERVER_PORT = "server.port";
    private static final String MANAGEMENT_PORT = MANAGEMENT + "port";
    private static final String DEFAULT_HEALTH = "/actuator/health/";

    public record Route(String group, String path, int port, boolean disabled, boolean mismatch) {
    }

    private final Settings settings;
    private final int server;
    private final int management;
    private final boolean separate;
    private final boolean disabled;

    public ActuatorPaths(Settings settings) {
        this.settings = settings;
        server = port(SERVER_PORT, 8080);
        management = port(MANAGEMENT_PORT, server);
        separate = settings.declared(MANAGEMENT_PORT) && (management != server || management == 0);
        disabled = management == -1 || settings.matches(HEALTH + "enabled", "false")
                || settings.matches(HEALTH + "access", "none") || exposureDisabled();
    }

    public Optional<Route> match(String raw) {
        String path = raw.split("[?#]", 2)[0];
        if (!path.startsWith("/")) {
            return Optional.empty();
        }
        Optional<String> root = root();
        for (String group : List.of("liveness", "readiness")) {
            boolean off = disabled || disabledGroup(group);
            Optional<Route> alias = additional(group, path, off);
            if (alias.isPresent()) {
                return alias;
            }
            if (root.isEmpty()) {
                continue;
            }
            String fullPath = root.get() + "/" + group;
            boolean wrong = !path.equals(fullPath);
            if (!wrong || path.equals(DEFAULT_HEALTH + group)) {
                int expected = settings.declared(MANAGEMENT_PORT) || settings.declared(SERVER_PORT) ? management : 0;
                return Optional.of(new Route(group, fullPath, expected, off, wrong));
            }
        }
        return Optional.empty();
    }

    private boolean disabledGroup(String name) {
        return settings.matches(PROBES + "enabled", "false") && !settings.declared(GROUPS + name + ".include")
                && !settings.declared(GROUPS + name + ".include[0]")
                && !settings.declared(GROUPS + name + ".additional-path")
                && !settings.declared(GROUPS + name + ".exclude");
    }

    private boolean exposureDisabled() {
        List<String> exclude = settings.values(WEB + "exposure.exclude").orElse(List.of());
        if (exclude.contains("*") || exclude.contains("health")) {
            return true;
        }
        List<String> include = settings.values(WEB + "exposure.include").orElse(List.of());
        return !include.isEmpty() && !include.contains("*") && !include.contains("health");
    }

    private Optional<Route> additional(String group, String path, boolean off) {
        String fallback = "";
        if (settings.matches(PROBES + "add-additional-paths", "true")) {
            fallback = group.equals("liveness") ? "server:/livez" : "server:/readyz";
        }
        String value = settings.setting(GROUPS + group + ".additional-path", fallback).orElse("");
        if (!validAlias(value)) {
            return Optional.empty();
        }
        int colon = value.indexOf(':');
        String scope = value.substring(0, colon);
        String alternative = value.substring(colon + 1);
        if (!path.equals(alternative) || !scope.equals("management") && !scope.equals("server")) {
            return Optional.empty();
        }
        int expected = scope.equals("server") ? server : management;
        return Optional.of(new Route(group, alternative, expected, off, false));
    }

    public static boolean validAlias(String value) {
        int colon = value.indexOf(':');
        if (colon < 1 || colon != value.lastIndexOf(':') || colon == value.length() - 1) {
            return false;
        }
        String path = value.substring(colon + 1);
        return !value.substring(0, colon).isBlank() && path.indexOf('/', path.startsWith("/") ? 1 : 0) < 0;
    }

    private Optional<String> root() {
        if (separate && (server < 0 || management == 0)) {
            return Optional.empty();
        }
        String prefix = separate ? MANAGEMENT + "base-path" : settings.declared("spring.webflux.base-path")
                ? "spring.webflux.base-path" : "server.servlet.context-path";
        Optional<String> scope = settings.setting(prefix, "");
        Optional<String> web = settings.setting(WEB + "base-path", "/actuator");
        Optional<String> health = settings.setting(WEB + "path-mapping.health", "health");
        if (scope.isEmpty() || web.isEmpty() || health.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(segment(scope.get()) + segment(web.get()) + segment(health.get()));
    }

    private String segment(String value) {
        if (value.isBlank() || value.equals("/")) {
            return "";
        }
        String path = value.startsWith("/") ? value : "/" + value;
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private int port(String key, int fallback) {
        try {
            return Integer.parseInt(settings.setting(key, Integer.toString(fallback)).orElse("0"));
        } catch (NumberFormatException unknown) {
            return 0;
        }
    }
}
