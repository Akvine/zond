package ru.akvine.zond.rules.support.protobuf;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/** Имена типов относительны к пакету. Члены oneof используют то же пространство номеров, что и сообщение. */
public record ProtoDocument(Path file, String syntax, String namespace, String javaPackage, List<Schema> schemas,
                            List<Rpc> methods, boolean complete) {
    public ProtoDocument {
        schemas = List.copyOf(schemas);
        methods = List.copyOf(methods);
    }

    public record Rpc(String service, String method, boolean streamInput, boolean streamOutput, int line) {
    }

    public record Member(String name, long number, String type, String label, int line) {
    }

    public record Schema(String name, int line, boolean enumeration, boolean allowAlias, List<Member> members,
                         Set<String> names, NavigableMap<Long, Long> ranges) {
        public Schema {
            members = List.copyOf(members);
            names = Set.copyOf(names);
            ranges = Collections.unmodifiableNavigableMap(new TreeMap<>(ranges));
        }

        public boolean reserved(long number) {
            Map.Entry<Long, Long> start = ranges.floorEntry(number);
            return start != null && number <= start.getValue();
        }
    }

    public static final class Builder {
        private final String name;
        private final int line;
        private final boolean enumeration;
        private final List<Member> members = new ArrayList<>();
        private final Set<String> names = new HashSet<>();
        private final NavigableMap<Long, Long> ranges = new TreeMap<>();
        private boolean alias;

        public Builder(String name, int line, boolean enumeration) {
            this.name = name;
            this.line = line;
            this.enumeration = enumeration;
        }

        public String name() {
            return name;
        }

        public boolean enumeration() {
            return enumeration;
        }

        public void add(Member member) {
            members.add(member);
        }

        public void allowAlias(boolean enabled) {
            alias = enabled;
        }

        public void reserve(String value) {
            names.add(value);
        }

        public void reserve(long first, long last) {
            if (first > last) {
                return;
            }
            Map.Entry<Long, Long> before = ranges.floorEntry(first);
            if (before != null && before.getValue() >= first) {
                first = before.getKey();
                last = Math.max(last, before.getValue());
            }
            Map.Entry<Long, Long> current = ranges.ceilingEntry(first);
            while (current != null && current.getKey() <= last) {
                last = Math.max(last, current.getValue());
                ranges.remove(current.getKey());
                current = ranges.ceilingEntry(first);
            }
            ranges.put(first, last);
        }

        public Schema build() {
            return new Schema(name, line, enumeration, alias, members, names, ranges);
        }
    }
}
