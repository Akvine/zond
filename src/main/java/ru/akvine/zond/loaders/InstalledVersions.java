package ru.akvine.zond.loaders;

import org.eclipse.aether.util.version.GenericVersionScheme;
import org.eclipse.aether.version.InvalidVersionSpecificationException;
import org.eclipse.aether.version.Version;
import org.eclipse.aether.version.VersionConstraint;
import org.eclipse.aether.version.VersionScheme;

import java.util.Collection;
import java.util.Optional;
import java.util.function.Predicate;

/** Отбор локально доступной версии. Maven Resolver используется только для сравнения, без репозиториев и транспорта. */
public final class InstalledVersions {
    private static final VersionScheme SCHEME = new GenericVersionScheme();
    private static final int MAX_REQUEST = 4096;
    private static final int MAX_VERSION = 256;

    private InstalledVersions() {
    }

    public record Candidate(String name, Version version) {
        public boolean preferredTo(Candidate previous, String requested) {
            if (previous == null) {
                return true;
            }
            int comparison = version.compareTo(previous.version());
            if (comparison != 0) {
                return comparison > 0;
            }
            if (requested.equals("[" + name + "]") || requested.equals("[" + previous.name() + "]")) {
                return requested.equals("[" + name + "]");
            }
            return name.length() == previous.name().length()
                    ? name.compareTo(previous.name()) < 0 : name.length() < previous.name().length();
        }
    }

    public record Selection(String prefix, VersionConstraint range) {
        public Optional<Candidate> match(String version) {
            if (version.isBlank() || version.length() > MAX_VERSION || !version.startsWith(prefix)) {
                return Optional.empty();
            }
            try {
                Version parsed = SCHEME.parseVersion(version);
                if (range == null || range.containsVersion(parsed)) {
                    return Optional.of(new Candidate(version, parsed));
                }
            } catch (InvalidVersionSpecificationException | IllegalArgumentException ignored) {
                // Неизвестная версия не подтверждает попадание в диапазон.
            }
            return Optional.empty();
        }
    }

    public static Optional<Selection> selection(String requested) {
        if (requested.length() > MAX_REQUEST) {
            return Optional.empty();
        }
        if (requested.startsWith("[") || requested.startsWith("(")) {
            if (requested.contains("$")) {
                return Optional.empty();
            }
            try {
                return Optional.of(new Selection("", SCHEME.parseVersionConstraint(requested)));
            } catch (InvalidVersionSpecificationException | IllegalArgumentException invalid) {
                return Optional.empty();
            }
        }
        if (requested.isEmpty() || requested.contains("$") || requested.equals("+")) {
            return Optional.of(new Selection("", null));
        }
        if (requested.endsWith(".+")) {
            return Optional.of(new Selection(requested.substring(0, requested.length() - 1), null));
        }
        return Optional.empty();
    }

    public static Optional<String> latest(String requested, Collection<String> installed, Predicate<String> available) {
        Optional<Selection> filter = selection(requested);
        if (filter.isEmpty()) {
            return Optional.empty();
        }
        Candidate best = null;
        for (String version : installed) {
            Candidate candidate = filter.get().match(version).orElse(null);
            if (candidate != null && candidate.preferredTo(best, requested) && available.test(version)) {
                best = candidate;
            }
        }
        return best == null ? Optional.empty() : Optional.of(best.name());
    }
}
