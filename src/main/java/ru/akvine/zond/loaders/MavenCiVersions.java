package ru.akvine.zond.loaders;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Читает только три литеральные части CI-версии. Остальные параметры и команды Maven не интерпретируются. */
public final class MavenCiVersions {
    private static final long MAX_BYTES = 64 * 1024;
    private static final Pattern DEFINITION = Pattern.compile("(?:-D|--define=)(revision|sha1|changelist)=([\\w.+-]{0,192})");

    private MavenCiVersions() {
    }

    public static Map<String, String> read(Path root) {
        Path directory = Files.isDirectory(root) ? root : root.toAbsolutePath().getParent();
        if (directory == null) {
            return Map.of();
        }
        Path config = directory.resolve(".mvn/maven.config");
        try {
            if (Files.isSymbolicLink(config.getParent()) || !Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(config) > MAX_BYTES) {
                return Map.of();
            }
            Map<String, String> values = new LinkedHashMap<>();
            for (String line : Files.readAllLines(config, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.stripLeading().startsWith("#") || line.contains("\"") || line.contains("'")) {
                    continue;
                }
                for (String argument : line.strip().split("\\s+")) {
                    if (argument.startsWith("#")) {
                        break;
                    }
                    Matcher definition = DEFINITION.matcher(argument);
                    if (definition.matches()) {
                        values.put(definition.group(1), definition.group(2));
                    }
                }
            }
            return Map.copyOf(values);
        } catch (IOException | SecurityException inaccessible) {
            return Map.of();
        }
    }
}
