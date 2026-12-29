package ru.akvine.zond.rules.support.identifiers;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Предметная часть имени. Суффикс начинается на границе слова, так что valid и grid здесь не идентификаторы. */
public record IdentifierName(String property, String subject, String suffix) {
    private static final List<String> SUFFIXES = List.of("Uuid", "UUID", "Id", "ID", "_uuid", "_id");
    private static final Set<String> UNSPECIFIC = Set.of("other", "old", "new", "current", "active", "selected",
            "expected", "actual", "allowed", "blocked", "valid", "existing", "excluded", "external", "internal",
            "source", "target", "related", "previous", "next", "input", "output", "result", "first", "last", "all");

    public static Optional<IdentifierName> of(String input) {
        for (String end : SUFFIXES) {
            if (input.endsWith(end) && input.length() > end.length()) {
                String subject = input.substring(0, input.length() - end.length());
                if (subject.length() < 2 || UNSPECIFIC.contains(subject.toLowerCase(Locale.ROOT))) {
                    return Optional.empty();
                }
                return Optional.of(new IdentifierName(input, subject, end));
            }
        }
        return Optional.empty();
    }

    public static Optional<IdentifierName> key(String name) {
        int by = name.lastIndexOf("By");
        int start = by >= 0 ? by + 2 : name.startsWith("by") ? 2 : -1;
        if (start < 0 || start >= name.length() || !Character.isUpperCase(name.charAt(start))) {
            return Optional.empty();
        }
        return of(Character.toLowerCase(name.charAt(start)) + name.substring(start + 1));
    }

    public boolean distinct(IdentifierName other) {
        String left = subject.toLowerCase(Locale.ROOT);
        String right = other.subject.toLowerCase(Locale.ROOT);
        return suffix.equalsIgnoreCase(other.suffix) && !left.endsWith(right) && !right.endsWith(left);
    }

    public boolean mentionedIn(String method) {
        String key = Character.toUpperCase(property.charAt(0)) + property.substring(1);
        for (int index = method.indexOf(key); index >= 0; index = method.indexOf(key, index + 1)) {
            int after = index + key.length();
            if (after < method.length() && method.charAt(after) == 's') {
                after++;
            }
            if (after == method.length() || Character.isUpperCase(method.charAt(after))) {
                return true;
            }
        }
        return false;
    }
}
