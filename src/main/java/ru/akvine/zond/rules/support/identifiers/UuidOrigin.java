package ru.akvine.zond.rules.support.identifiers;

import java.util.UUID;

/** Известные биты заголовка UUID. Версия и вариант независимы, часть информации может отсутствовать. */
public record UuidOrigin(boolean identifier, int version, int variant) {
    public static final UuidOrigin OTHER = new UuidOrigin(false, -1, -1);
    public static final UuidOrigin UNKNOWN = new UuidOrigin(true, -1, -1);

    public static UuidOrigin standard(int version) {
        return new UuidOrigin(true, version, 2);
    }

    public static UuidOrigin from(UUID id) {
        return new UuidOrigin(true, id.version(), id.variant());
    }

    public UuidOrigin merge(UuidOrigin other) {
        if (!identifier || !other.identifier) {
            return OTHER;
        }
        return new UuidOrigin(true, version == other.version ? version : -1,
                variant == other.variant ? variant : -1);
    }
}
