package ru.akvine.zond.rules.files;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;

/** Настройки генерации equals по исходному каталогу. Импорты читаются только из снимка проекта. */
public final class LombokEqualitySettings {
    private static final String CONFIG = "lombok.config";
    private static final String CALL_SUPER = "lombok.equalsandhashcode.callsuper";
    private static final String DIRECT = "lombok.equalsandhashcode.donotusegetters";
    private static final String STOP = "config.stopbubbling";
    private static final int MAX_IMPORTS = 24;
    private static final Settings UNKNOWN = new Settings(Mode.UNKNOWN, null);

    private final Path root;
    private final Map<Path, List<String>> files = new HashMap<>();
    private final Map<Path, Settings> parsed = new HashMap<>();

    public enum Mode {
        CALL, SKIP, WARN, UNKNOWN
    }

    public record Settings(Mode mode, Boolean stop, Boolean direct) {
        public Settings(Mode mode, Boolean stop) {
            this(mode, stop, null);
        }
    }

    public LombokEqualitySettings(ScanContext context) {
        root = context.root().toAbsolutePath().normalize();
        for (TextFile file : context.folderFiles()) {
            if (file.type() == TextFileType.LOMBOK_CONFIG) {
                files.put(root.resolve(file.path()).normalize(), file.lines());
            }
        }
    }

    public Mode forSource(Path source) {
        return resolve(source).mode();
    }

    /** Каждый ключ наследуется независимо. Локальная настройка callSuper не сбрасывает doNotUseGetters. */
    public Settings resolve(Path source) {
        if (files.isEmpty()) {
            return new Settings(Mode.WARN, false, false);
        }
        Mode mode = null;
        Boolean direct = null;
        Path directory = root.resolve(source).normalize().getParent();
        while (directory != null && directory.startsWith(root)) {
            Path file = directory.resolve(CONFIG);
            if (files.containsKey(file)) {
                Settings local = read(file, new HashSet<>());
                if (mode == null) {
                    mode = local.mode();
                }
                if (direct == null) {
                    direct = local.direct();
                }
                if (mode != null && direct != null || Boolean.TRUE.equals(local.stop())) {
                    break;
                }
            }
            directory = directory.getParent();
        }
        return new Settings(mode == null ? Mode.WARN : mode, false, Boolean.TRUE.equals(direct));
    }

    public Settings read(Path file, Set<Path> visiting) {
        Settings known = parsed.get(file);
        if (known != null) {
            return known;
        }
        List<String> lines = files.get(file);
        if (lines == null || visiting.size() >= MAX_IMPORTS || !visiting.add(file)) {
            return UNKNOWN;
        }
        Mode mode = null;
        Boolean stop = null;
        Boolean direct = null;
        for (String line : lines) {
            String text = line.strip();
            if (text.isEmpty() || text.startsWith("#")) {
                continue;
            }
            if (text.startsWith("import ")) {
                Settings other = imported(file, text.substring(7).strip(), visiting);
                if (other.mode() != null) {
                    mode = other.mode();
                }
                if (other.direct() != null) {
                    direct = other.direct();
                }
                if (other.stop() != null) {
                    stop = other.stop();
                }
                continue;
            }
            boolean clear = text.startsWith("clear ");
            int separator = text.indexOf('=');
            if (separator < 0 && !clear) {
                continue;
            }
            String key = (clear ? text.substring(6) : text.substring(0, separator)).strip();
            String value = clear ? "" : text.substring(separator + 1).strip();
            if (key.equalsIgnoreCase(CALL_SUPER)) {
                mode = clear ? Mode.WARN : mode(value);
            } else if (key.equalsIgnoreCase(DIRECT)) {
                direct = Boolean.parseBoolean(value);
            } else if (key.equalsIgnoreCase(STOP)) {
                stop = Boolean.parseBoolean(value);
            }
        }
        visiting.remove(file);
        Settings result = new Settings(mode, stop, direct);
        parsed.put(file, result);
        return result;
    }

    private Settings imported(Path source, String target, Set<Path> visiting) {
        try {
            Path file = source.resolveSibling(target).normalize();
            return file.startsWith(root) ? read(file, visiting) : UNKNOWN;
        } catch (InvalidPathException exception) {
            return UNKNOWN;
        }
    }

    private Mode mode(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "call" -> Mode.CALL;
            case "skip" -> Mode.SKIP;
            case "warn" -> Mode.WARN;
            default -> Mode.UNKNOWN;
        };
    }
}
