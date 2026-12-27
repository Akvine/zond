package ru.akvine.zond.rules.support.binding;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.TextFiles;

import java.util.Locale;
import java.util.regex.Pattern;

/** Проверяет описания окружения проекта без доступа к окружению компьютера, на котором идёт анализ. */
public final class ExternalSettings {
    private static final Pattern NOT_VARIABLE_SYMBOL = Pattern.compile("[^A-Z0-9]");

    private ExternalSettings() {
    }

    public static boolean supplied(String key, ScanContext context) {
        String variable = NOT_VARIABLE_SYMBOL.matcher(key.toUpperCase(Locale.ROOT)).replaceAll("_");
        Pattern mention = Pattern.compile("(?<![\\w.-])(" + Pattern.quote(variable) + "|" + Pattern.quote(key)
                + ")(?![\\w.-])");
        return context.textFiles().stream()
                .filter(file -> !TextFiles.isMigration(file))
                .flatMap(file -> file.lines().stream())
                .anyMatch(line -> mention.matcher(line).find());
    }
}
