package ru.akvine.zond.loaders;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

public final class ResourceLines {
    private ResourceLines() {
    }

    /** Properties иногда сохранены в кодировке java.util.Properties.load(InputStream). */
    public static List<String> read(Path file) throws IOException {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (CharacterCodingException malformed) {
            if (!file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".properties")) {
                throw malformed;
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.ISO_8859_1);
            boolean assignment = false;
            for (String line : lines) {
                if (line.chars().anyMatch(value -> Character.isISOControl(value) && value != '\t' && value != '\f')) {
                    throw malformed;
                }
                String value = line.stripLeading();
                if (!value.startsWith("#") && !value.startsWith("!") && (value.indexOf('=') > 0
                        || value.indexOf(':') > 0 || value.indexOf(' ') > 0 || value.indexOf('\t') > 0)) {
                    assignment = true;
                }
            }
            if (!assignment) {
                throw malformed;
            }
            return lines;
        }
    }
}
