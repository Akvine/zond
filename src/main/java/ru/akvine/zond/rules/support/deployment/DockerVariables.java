package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.rules.files.Dockerfiles.Instruction;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** ARG перед FROM видны в имени образа. Для RUN и ENV их нужно объявить в самом этапе. */
public final class DockerVariables {
    private static final Set<String> PLATFORMS = Set.of("BUILDPLATFORM", "BUILDOS", "BUILDARCH", "BUILDVARIANT",
            "TARGETPLATFORM", "TARGETOS", "TARGETARCH", "TARGETVARIANT", "TARGETOSVERSION", "BUILDOSVERSION");
    private static final Pattern VARIABLE = Pattern.compile(
            "(?<![\\\\$])\\$(?:([A-Za-z_]\\w*)|\\{([A-Za-z_]\\w*)(?:(:[+-])([^{}]*))?})");
    private static final int MAX_EXPANDED = 16_384;
    private static final int MAX_VARIABLES = 256;
    private final Map<String, Word> environment = new HashMap<>();
    private final Map<String, Word> arguments = new HashMap<>();
    private int forwardedOptions;

    public DockerVariables() {
    }

    public DockerVariables(DockerVariables parent) {
        environment.putAll(parent.environment);
        arguments.putAll(parent.arguments);
        forwardedOptions = parent.forwardedOptions;
    }

    public Map<String, Word> environment() {
        return Map.copyOf(environment);
    }

    public int forwardedOptions() {
        return forwardedOptions;
    }

    public void declare(Instruction arg, DockerVariables global, Map<String, String> supplied) {
        if (arguments.size() >= MAX_VARIABLES) {
            return;
        }
        String text = arg.arguments();
        int equals = text.indexOf('=');
        String name = equals < 0 ? text : text.substring(0, equals);
        if (!name.matches("[A-Za-z_]\\w*")) {
            return;
        }
        String value = supplied.get(name);
        if (value == null && equals >= 0) {
            value = expand(unquote(text.substring(equals + 1)));
        }
        if (value == null) {
            Word prior = arguments.getOrDefault(name, global.arguments.get(name));
            value = prior != null ? prior.text() : "$?";
        }
        arguments.put(name, new Word(value, arg.line()));
    }

    public void clearEnvironment() {
        environment.clear();
        forwardedOptions = 0;
    }

    public void assign(Instruction env) {
        if (env.arguments().startsWith("--unset ")) {
            environment.remove(env.arguments().substring(8).trim());
            return;
        }
        List<Word> words = LaunchWords.words(new Word(env.arguments(), env.line()));
        if (words.isEmpty() || environment.size() + words.size() > MAX_VARIABLES) {
            return;
        }
        Map<String, Word> changes = new HashMap<>();
        if (!words.getFirst().text().contains("=")) {
            String name = words.getFirst().text();
            setting(changes, name, unquote(env.arguments().substring(name.length()).trim()), env.line());
        } else {
            for (Word word : words) {
                String text = word.text();
                int equals = text.indexOf('=');
                if (equals > 0) {
                    setting(changes, text.substring(0, equals), text.substring(equals + 1), env.line());
                }
            }
        }
        // Все пары одного ENV вычисляются из старого окружения.
        environment.putAll(changes);
    }

    private void setting(Map<String, Word> changes, String name, String raw, int line) {
        if (Set.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").contains(name)
                && environment.containsKey("JAVA_OPTS") && raw.matches(".*\\$(JAVA_OPTS\\b|\\{JAVA_OPTS}).*")) {
            forwardedOptions = environment.get("JAVA_OPTS").line();
        }
        changes.put(name, new Word(expand(raw), line));
    }

    public void missingFrom(String from, Consumer<String> missing) {
        Matcher match = VARIABLE.matcher(from);
        Set<String> seen = new HashSet<>();
        while (match.find()) {
            String name = name(match);
            if (match.group(3) == null && !arguments.containsKey(name) && !PLATFORMS.contains(name)
                    && seen.add(name)) {
                missing.accept(name);
            }
        }
    }

    public String expand(String text) {
        if (text.length() > MAX_EXPANDED) {
            return "$?";
        }
        if (text.indexOf('$') < 0) {
            return text;
        }
        StringBuilder result = new StringBuilder();
        Matcher match = VARIABLE.matcher(text);
        int start = 0;
        while (match.find()) {
            String name = name(match);
            Word word = environment.getOrDefault(name, arguments.get(name));
            String value = word == null ? "" : word.text();
            if (":-".equals(match.group(3)) && value.isEmpty() || ":+".equals(match.group(3)) && !value.isEmpty()) {
                value = match.group(4);
            } else if (word == null || ":+".equals(match.group(3))) {
                value = "$?";
            }
            result.append(text, start, match.start()).append(value);
            start = match.end();
            if (result.length() > MAX_EXPANDED) {
                return "$?";
            }
        }
        return result.append(text, start, text.length()).toString();
    }

    private static String name(Matcher match) {
        return match.group(1) != null ? match.group(1) : match.group(2);
    }

    private static String unquote(String value) {
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                || value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}
