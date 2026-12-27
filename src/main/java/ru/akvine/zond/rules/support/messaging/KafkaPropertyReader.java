package ru.akvine.zond.rules.support.messaging;

import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.binding.ProfileSettings;
import ru.akvine.zond.rules.support.messaging.KafkaSettings.Role;
import ru.akvine.zond.rules.support.messaging.KafkaSettings.Value;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class KafkaPropertyReader {
    private static final String COMMON = "spring.kafka.properties";
    private static final String PRODUCER = "spring.kafka.producer.";
    private static final String CONSUMER = "spring.kafka.consumer.";
    private static final String LISTENER = "spring.kafka.listener.";
    private static final Map<String, String> SENDER = Map.of("acks", "acks", "retries", "retries",
            "transaction-id-prefix", "transaction-id-prefix");
    private static final Map<String, String> READER = Map.of("enable-auto-commit", "enable.auto.commit",
            "heartbeat-interval", "heartbeat.interval.ms", "max-poll-records", "max.poll.records",
            "isolation-level", "isolation.level", "group-id", "group.id");
    private static final Set<String> PRODUCER_KEYS = Set.of("acks", "retries", "enable.idempotence",
            "max.in.flight.requests.per.connection", "delivery.timeout.ms", "request.timeout.ms",
            "linger.ms", "transactional.id");
    private static final Set<String> CONSUMER_KEYS = Set.of("enable.auto.commit", "heartbeat.interval.ms",
            "session.timeout.ms", "group.protocol", "max.poll.interval.ms", "max.poll.records",
            "isolation.level", "group.id", "group.instance.id", "partition.assignment.strategy");

    private KafkaPropertyReader() {
    }

    public static void add(ProfileSettings group, List<KafkaSettings> result) {
        if (!hasKafka(group.base()) && !hasKafka(group.overrides())) {
            return;
        }
        add(group, result, Role.PRODUCER, PRODUCER, SENDER, PRODUCER_KEYS);
        add(group, result, Role.CONSUMER, CONSUMER, READER, CONSUMER_KEYS);
    }

    private static boolean hasKafka(Map<String, ProfileSettings.Value> group) {
        return group.keySet().stream().anyMatch(key -> key.startsWith("spring.kafka."));
    }

    private static void add(ProfileSettings group, List<KafkaSettings> result, Role role, String prefix,
            Map<String, String> direct, Set<String> keys) {
        // KafkaProperties сначала собирает общие настройки, затем типизированные, затем карту конкретного клиента.
        Map<String, Value> values = new HashMap<>();
        readMap(group, values, COMMON, keys);
        direct.forEach((key, name) -> read(group, values, prefix + key, name, key.equals("heartbeat-interval")));
        readMap(group, values, prefix + "properties", keys);
        if (role == Role.CONSUMER) {
            read(group, values, LISTENER + "type", "listener.type", false);
            read(group, values, LISTENER + "ack-mode", "ack-mode", false);
            read(group, values, LISTENER + "concurrency", "concurrency", false);
        }
        if (!values.isEmpty()) {
            result.add(new KafkaSettings(role, Map.copyOf(values), group));
        }
    }

    private static void readMap(ProfileSettings group, Map<String, Value> values, String prefix, Set<String> keys) {
        for (String key : keys) {
            String[] forms = {prefix + "." + key, prefix + ".[" + key + "]", prefix + "[" + key + "]"};
            Value candidate = null;
            for (String form : forms) {
                ProfileSettings.Value property = group.get(form).orElse(null);
                if (property == null || !form.equals(property.property().key())) {
                    continue;
                }
                Value value = new Value(property.raw(), property, null, group.explicit(form));
                if (candidate == null || value.explicit() && !candidate.explicit()) {
                    candidate = value;
                } else if (value.explicit() == candidate.explicit() && !value.text().equals(candidate.text())) {
                    candidate = new Value("", property, null, value.explicit());
                }
            }
            if (candidate != null) {
                values.put(key, candidate);
            }
        }
    }

    private static void read(ProfileSettings group, Map<String, Value> values, String key, String name,
            boolean duration) {
        group.get(key).ifPresent(property -> {
            String raw = duration ? Long.toString(Evidence.millis(property.raw())) : property.raw();
            values.put(name, new Value(raw, property, null, group.explicit(key)));
        });
    }
}
