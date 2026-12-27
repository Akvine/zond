package ru.akvine.zond.parsers;

import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Статически разрешимые строковые и именованные аргументы объявления зависимости. */
public record GradleLibrary(String scope, String group, String artifact, String version,
                            String classifier, String extension, boolean platform) {
    private static final Pattern INVOCATION = Pattern.compile(
            "^(\\w+)\\s*\\(?\\s*(?:(enforcedPlatform|platform)\\s*\\(\\s*)?");
    private static final Pattern COORDINATE = Pattern.compile("(['\"])([^'\"\\s]+)\\1\\s*+(?=\\)|,|$)");
    private static final Pattern OPTION = Pattern.compile(
            "(\\w+)\\s*[:=]\\s*(?:(['\"])([^'\"]*)\\2|([\\w.]+))\\s*+(?:,\\s*+|\\)|$)");

    public static Optional<GradleLibrary> parse(String text, Map<String, String> variables) {
        Matcher invocation = INVOCATION.matcher(text);
        if (!invocation.find() || invocation.end() == text.length()) {
            return Optional.empty();
        }
        String scope = invocation.group(1);
        boolean platform = invocation.group(2) != null;
        Matcher coordinate = COORDINATE.matcher(text).region(invocation.end(), text.length());
        if (coordinate.lookingAt()) {
            String value = GradleScript.substitute(coordinate.group(2), variables);
            return notation(scope, platform, value);
        }
        Matcher field = OPTION.matcher(text).region(invocation.end(), text.length());
        String group = "";
        String artifact = "";
        String version = "";
        String classifier = "";
        String extension = "";
        while (field.lookingAt()) {
            String value = field.group(3) != null ? GradleScript.substitute(field.group(3), variables)
                    : variables.getOrDefault(field.group(4), "$" + field.group(4));
            switch (field.group(1)) {
                case "group" -> group = value;
                case "name" -> artifact = value;
                case "version" -> version = value;
                case "classifier" -> classifier = value;
                case "ext", "extension" -> extension = value;
                default -> {
                    // Прочие опции не задают координаты.
                }
            }
            field.region(field.end(), text.length());
        }
        if (group.isEmpty() || artifact.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new GradleLibrary(scope, group, artifact, version, classifier, extension, platform));
    }

    public static Optional<GradleLibrary> notation(String scope, boolean platform, String value) {
        String[] parts = value.split("@", -1);
        String[] module = parts[0].split(":", -1);
        if (parts.length > 2 || module.length < 2 || module.length > 4 || module[0].isEmpty() || module[1].isEmpty()) {
            return Optional.empty();
        }
        String version = module.length > 2 ? module[2] : "";
        String classifier = module.length > 3 ? module[3] : "";
        String extension = parts.length > 1 ? parts[1] : "";
        return Optional.of(new GradleLibrary(scope, module[0], module[1], version, classifier, extension, platform));
    }
}
