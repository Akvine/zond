package ru.akvine.zond.rules.support;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Захват блокировки продолжается до последнего парного unlock, включая рекурсивные вызовы. */
public final class TaskLocks {
    private static final String READER = "read:";
    private static final String WRITER = "write:";
    private final Map<String, Hold> held = new HashMap<>();

    /** Метка различает два критических участка на одном мониторе. */
    public record Hold(Object token, int depth) {}

    public void enter(String key) {
        if (key != null) {
            held.compute(key, (name, old) -> old == null ? new Hold(new Object(), 1)
                    : new Hold(old.token(), old.depth() + 1));
        }
    }

    public void leave(String key) {
        if (key != null) {
            held.computeIfPresent(key, (name, old) -> old.depth() == 1 ? null
                    : new Hold(old.token(), old.depth() - 1));
        }
    }

    public TaskLocks copy() {
        TaskLocks result = new TaskLocks();
        result.held.putAll(held);
        return result;
    }

    public void retainCommon(TaskLocks alternative) {
        held.entrySet().removeIf(entry -> !alternative.held.containsKey(entry.getKey()));
        held.replaceAll((key, left) -> {
            Hold right = alternative.held.get(key);
            Object token = left.token() == right.token() ? left.token() : new Object();
            return new Hold(token, Math.min(left.depth(), right.depth()));
        });
    }

    public Set<String> names() {
        return Set.copyOf(held.keySet());
    }

    public Map<String, Hold> snapshot() {
        return Map.copyOf(held);
    }

    public Set<String> continuousSince(Map<String, Hold> earlier) {
        if (earlier.isEmpty() || held.isEmpty()) {
            return Set.of();
        }
        Map<String, Hold> common = new HashMap<>(held);
        common.entrySet().removeIf(entry -> {
            Hold previous = earlier.get(entry.getKey());
            return previous == null || previous.token() != entry.getValue().token();
        });
        return Set.copyOf(common.keySet());
    }

    public static String view(String owner, boolean write) {
        return owner == null ? null : (write ? WRITER : READER) + owner;
    }

    public static String explicit(String name) {
        if (name == null || name.startsWith(READER) || name.startsWith(WRITER)) {
            return name;
        }
        return "lock:" + name;
    }

    /** Два читателя могут выполняться одновременно, запись под readLock их не сериализует. */
    public static boolean excludeEachOther(Set<String> first, Set<String> second) {
        for (String lock : first) {
            if (lock.startsWith(READER)) {
                if (second.contains(WRITER + lock.substring(READER.length()))) {
                    return true;
                }
            } else if (second.contains(lock) || lock.startsWith(WRITER)
                    && second.contains(READER + lock.substring(WRITER.length()))) {
                return true;
            }
        }
        return false;
    }
}
