package ru.akvine.zond.rules.files;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Отсутствие настройки и явно заданное, но неизвестное выражение по-разному влияют на выбор версии. */
public record JavaCompilation(Level release, Level target, Level source, Level toolchain, Level convention,
                              JavacModules modules) {
    public static final Level ABSENT = new Level(0, 0);
    public static final JavaCompilation UNKNOWN = new JavaCompilation(ABSENT, ABSENT, ABSENT, ABSENT, ABSENT);

    public JavaCompilation(Level release, Level target, Level source, Level toolchain, Level convention) {
        this(release, target, source, toolchain, convention, JavacModules.EMPTY);
    }

    public record Level(int value, int line) {
        private static final Pattern VERSION = Pattern.compile("(?:(?:JavaVersion\\.)?VERSION_)?(?:1[._])?([1-9]\\d?)");

        public static Level parse(String value, int line) {
            Matcher matcher = VERSION.matcher(value.trim());
            return new Level(matcher.matches() ? Integer.parseInt(matcher.group(1)) : 0, line);
        }

        public boolean declared() {
            return line > 0;
        }
    }

    /** --release задаёт и формат class-файла, и доступный API. Версия компилятора может быть выше. */
    public int explicitTarget() {
        return release.declared() ? release.value() : target.value();
    }

    public int runtime() {
        if (release.declared() || target.declared()) {
            return explicitTarget();
        }
        if (source.declared()) {
            return source.value();
        }
        return toolchain.declared() ? toolchain.value() : convention.value();
    }
}
