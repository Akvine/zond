package ru.akvine.zond.rules.support.deployment;

import java.util.ArrayList;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Разбирает простую команду без выполнения скрипта. Составные команды и подстановки процессов не раскрывает. */
public final class LaunchWords {
    private static final int MAX_LENGTH = 16_384;
    private static final int MAX_ARGUMENTS = 512;
    private static final Pattern KUBE_VARIABLE = Pattern.compile("\\$\\(([A-Za-z_]\\w*)\\)");
    private static final Pattern SHELL_VARIABLE = Pattern.compile("\\$(?:\\{([A-Za-z_]\\w*)}|([A-Za-z_]\\w*))");
    private static final Set<String> SHELLS = Set.of("sh", "bash", "ash", "dash");

    private LaunchWords() {
    }

    public record Word(String text, int line) {
        public String basename() {
            return text.substring(text.lastIndexOf('/') + 1);
        }
    }

    public static List<Word> words(Word value) {
        return split(value, false);
    }

    private static List<Word> split(Word value, boolean shell) {
        String text = value.text();
        if (text.length() > MAX_LENGTH) {
            return List.of();
        }
        List<Word> result = new ArrayList<>();
        StringBuilder token = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (quote == 0 && Character.isWhitespace(current)) {
                if (!token.isEmpty()) {
                    result.add(new Word(token.toString(), value.line()));
                    token.setLength(0);
                }
                if (result.size() > MAX_ARGUMENTS || shell && current == '\n') {
                    return List.of();
                }
            } else if (current == quote && quote != 0) {
                quote = 0;
            } else if (quote == 0 && (current == '"' || current == '\'')) {
                quote = current;
            } else if (shell && (current == '`' || quote == 0 && ";&|<>".indexOf(current) >= 0)) {
                return List.of();
            } else if (current == '\\' && quote != '\'' && i + 1 < text.length()) {
                token.append(text.charAt(++i));
            } else if (shell && quote == '\'' && current == '$') {
                token.append("\\$");
            } else {
                token.append(current);
            }
        }
        if (quote != 0) {
            return List.of();
        }
        if (!token.isEmpty()) {
            result.add(new Word(token.toString(), value.line()));
        }
        return result;
    }

    public record Launch(List<Word> command, Map<String, Word> environment, boolean exec, boolean shell,
                         boolean optionsUsed) {
    }

    private static final Pattern ASSIGNMENT = Pattern.compile("[A-Za-z_]\\w*=.*");
    private static final Pattern SHELL_FLAG = Pattern.compile("-[elx]*c");

    public static List<Word> command(List<Word> command, Map<String, Word> env, boolean kube) {
        return resolve(command, env, kube).command();
    }

    public static Launch resolve(List<Word> command, Map<String, Word> env, boolean kube) {
        if (command.isEmpty() || command.size() > MAX_ARGUMENTS) {
            return new Launch(List.of(), env, false, false, false);
        }
        List<Word> expanded = kube ? expand(command, env, KUBE_VARIABLE, false) : command;
        boolean shell = expanded.size() >= 3 && SHELLS.contains(expanded.getFirst().basename())
                && SHELL_FLAG.matcher(expanded.get(1).text()).matches();
        boolean exec = false;
        boolean used = kube && usesOptions(command, "$(JAVA_OPTS)");
        Map<String, Word> variables = env;
        if (shell) {
            List<Word> script = split(expanded.get(2), true);
            int start = 0;
            while (start < script.size() && ASSIGNMENT.matcher(script.get(start).text()).matches()) {
                if (start == 0) {
                    variables = new java.util.HashMap<>(env);
                }
                Word assignment = script.get(start++);
                int equals = assignment.text().indexOf('=');
                variables.put(assignment.text().substring(0, equals),
                        new Word(assignment.text().substring(equals + 1), assignment.line()));
            }
            if (start < script.size() && script.get(start).text().equals("exec")) {
                start++;
                exec = true;
            }
            List<Word> args = script.subList(start, script.size());
            used |= usesOptions(args, "$JAVA_OPTS") || usesOptions(args, "${JAVA_OPTS}");
            expanded = expand(args, env, SHELL_VARIABLE, true);
        }
        return new Launch(expanded, variables, exec, shell, used);
    }

    private static boolean usesOptions(List<Word> command, String reference) {
        for (Word item : command) {
            if (item.text().equals("-jar") || item.text().equals("-m") || item.text().equals("--module")) {
                break;
            }
            if (item.text().equals(reference)) {
                return true;
            }
        }
        return false;
    }

    private static List<Word> expand(List<Word> words, Map<String, Word> env, Pattern variable, boolean split) {
        List<Word> result = new ArrayList<>();
        int length = 0;
        for (Word word : words) {
            Matcher match = variable.matcher(word.text());
            if (!match.matches()) {
                result.add(word);
                continue;
            }
            String name = match.group(1) != null ? match.group(1) : match.group(2);
            Word replacement = env.get(name);
            if (replacement == null) {
                result.add(word);
                continue;
            }
            length += replacement.text().length();
            if (length > MAX_LENGTH) {
                return List.of();
            }
            if (split) {
                result.addAll(words(replacement));
            } else {
                result.add(replacement);
            }
        }
        return result;
    }
}
