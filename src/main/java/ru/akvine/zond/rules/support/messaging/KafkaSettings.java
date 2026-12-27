package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.binding.ProfileSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Одна фабрика или один клиент в одном профиле. У producer и consumer разные приоритеты свойств. */
public record KafkaSettings(Role role, Map<String, Value> settings, ProfileSettings profile) {
    public enum Role {
        PRODUCER, CONSUMER
    }

    public record Value(String text, ProfileSettings.Value property, Node origin, boolean explicit) {
        public void report(Review scan, String detail) {
            if (property != null) {
                property.report(scan, detail);
            } else {
                scan.report(origin, detail);
            }
        }
    }

    public record Index(List<KafkaSettings> clients) {
        public static Index build(Review scan) {
            List<KafkaSettings> clients = new ArrayList<>();
            for (ProfileSettings group : ProfileSettings.of(scan.context())) {
                KafkaPropertyReader.add(group, clients);
            }
            KafkaClientMaps.add(scan, clients);
            return new Index(List.copyOf(clients));
        }
    }

    public static Stream<KafkaSettings> producers(Review scan) {
        return of(scan, Role.PRODUCER);
    }

    public static Stream<KafkaSettings> consumers(Review scan) {
        return of(scan, Role.CONSUMER);
    }

    public static Stream<KafkaSettings> withListeners(Review scan) {
        return Stream.concat(consumers(scan), KafkaListeners.of(scan).stream()
                .flatMap(listener -> listener.options().stream()));
    }

    private static Stream<KafkaSettings> of(Review scan, Role role) {
        Index index = scan.context().indexes().module(Index.class, () -> Index.build(scan));
        return index.clients().stream().filter(client -> client.role() == role);
    }

    public String text(String name) {
        Value value = settings.get(name);
        return value == null ? "" : value.text();
    }

    public boolean is(String name, String expected) {
        return expected.equalsIgnoreCase(text(name));
    }

    public long number(String name) {
        String raw = text(name);
        if (!raw.isEmpty()) {
            try {
                long value = Long.parseLong(raw);
                return value < 0 ? -1 : value;
            } catch (NumberFormatException ignored) {
                // Значение подставляется при запуске или не является целым числом.
            }
        }
        return -1;
    }

    public boolean transactional() {
        return fixed("transactional.id") || fixed("transaction-id-prefix");
    }

    public boolean fixed(String name) {
        String raw = text(name);
        return !raw.isBlank() && !raw.contains("${") && !raw.contains("#{");
    }

    /** Если менялся только профиль, указываем строку переопределения, даже если проверяемый предел в базе. */
    public void report(Review scan, String detail, String... names) {
        for (String name : names) {
            Value value = settings.get(name);
            if (value != null && value.explicit()) {
                value.report(scan, detail);
                return;
            }
        }
    }
}
