package ru.akvine.zond.rules.support.binding;

import org.springframework.util.unit.DataSize;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.SpringVersions.Version;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Имена свойств и границы поддержки в Spring Boot. Для неустановленной версии не заявляем о переименовании. */
public enum TomcatOption {
    MAX("server.tomcat.threads.max", Integer.class, 2, 3),
    MIN("server.tomcat.threads.min-spare", Integer.class, 2, 3),
    QUEUE("server.tomcat.threads.max-queue-capacity", Integer.class, 3, 3),
    CONNECTIONS("server.tomcat.max-connections", Integer.class),
    ACCEPT("server.tomcat.accept-count", Integer.class),
    FORM("server.tomcat.max-http-form-post-size", DataSize.class, 2, 2),
    SWALLOW("server.tomcat.max-swallow-size", DataSize.class),
    RESPONSE("server.tomcat.max-http-response-header-size", DataSize.class, 3, 1),
    REQUEST("server.max-http-request-header-size", DataSize.class, 3, 0),
    CONNECT("server.tomcat.connection-timeout", Duration.class),
    KEEP("server.tomcat.keep-alive-timeout", Duration.class),
    OLD_HEADERS("server.max-http-header-size", DataSize.class, 3, 2, REQUEST),
    OLD_MAX("server.tomcat.max-threads", Integer.class, 2, 5, MAX),
    OLD_MIN("server.tomcat.min-spare-threads", Integer.class, 2, 5, MIN),
    OLD_FORM("server.tomcat.max-http-post-size", DataSize.class, 2, 3, FORM),
    OLD_TIMEOUT("server.connection-timeout", Duration.class, 2, 3, CONNECT);

    private static final Map<String, TomcatOption> BY_KEY = index();
    private final String key;
    private final Class<?> type;
    private final int major;
    private final int minor;
    private final TomcatOption replacement;

    private TomcatOption(String key, Class<?> type) {
        this(key, type, 0, 0);
    }

    private TomcatOption(String key, Class<?> type, int major, int minor) {
        this(key, type, major, minor, null);
    }

    private TomcatOption(String key, Class<?> type, int major, int minor, TomcatOption replacement) {
        this.key = key;
        this.type = type;
        this.major = major;
        this.minor = minor;
        this.replacement = replacement;
    }

    public String key() {
        return key;
    }

    public Class<?> type() {
        return type;
    }

    public static TomcatOption named(String normalized) {
        return BY_KEY.get(normalized);
    }

    public boolean worker() {
        return this == MAX || this == MIN || this == QUEUE;
    }

    public boolean effective(Version version) {
        if (version == null) {
            return replacement == null;
        }
        return version.isAtLeast(major, minor, 0) == (replacement == null);
    }

    public String unsupported() {
        if (replacement != null) {
            return "С версии " + major + "." + minor + " укажите " + replacement.key;
        }
        if (this == REQUEST) {
            return "В Spring Boot 2 используйте " + OLD_HEADERS.key;
        }
        return "Свойство появилось в Spring Boot " + major + "." + minor;
    }

    public boolean ignored(long value) {
        return switch (this) {
            case FORM, OLD_FORM -> value == 0;
            case SWALLOW, CONNECT, KEEP, OLD_TIMEOUT -> false;
            default -> value <= 0;
        };
    }

    private static Map<String, TomcatOption> index() {
        Map<String, TomcatOption> options = new HashMap<>();
        for (TomcatOption option : values()) {
            options.put(ConfigKeys.normalize(option.key), option);
        }
        return Map.copyOf(options);
    }
}
