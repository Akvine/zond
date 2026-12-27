package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.JsonDocument;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Dockerfiles.Instruction;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Массив аргументов процесса. Shell-форма Dockerfile проходит через SHELL, строка Compose сама оболочку не добавляет. */
public record ContainerCommand(List<Word> words, boolean shellForm) {
    private static final Set<String> SHELLS = Set.of("sh", "bash", "ash", "dash");
    private static final ContainerCommand EMPTY = new ContainerCommand(List.of(), false);

    public ContainerCommand {
        words = List.copyOf(words);
    }

    public static ContainerCommand empty() {
        return EMPTY;
    }

    public static ContainerCommand docker(Instruction instruction, List<String> shell) {
        String text = instruction.arguments();
        int line = instruction.line();
        if (text.startsWith("[")) {
            Optional<List<String>> args = jsonArray(text);
            if (args.isEmpty()) {
                return unknown(line);
            }
            return new ContainerCommand(args.get().stream().map(s -> new Word(s, line)).toList(), false);
        }
        List<Word> command = new ArrayList<>();
        shell.forEach(s -> command.add(new Word(s, line)));
        command.add(new Word(text, line));
        return new ContainerCommand(command, true);
    }

    public static Optional<List<String>> jsonArray(String text) {
        if (text.length() > 65_536) {
            return Optional.empty();
        }
        return JsonDocument.parse(List.of("{\"args\":" + text + "}"), new ArrayList<>())
                .filter(root -> root.entries().size() == 1)
                .map(root -> root.get("args"))
                .filter(YamlNode::isList)
                .filter(array -> array.items().size() <= 512 && array.items().stream()
                        .allMatch(arg -> arg.scalarType() == YamlNode.ScalarType.STRING))
                .map(array -> array.items().stream().map(YamlNode::text).toList());
    }

    public static ContainerCommand of(YamlNode node, boolean kube) {
        if (node.isList()) {
            List<Word> args = new ArrayList<>();
            for (YamlNode item : node.items()) {
                if (!item.isScalar()) {
                    return unknown(node.line());
                }
                args.add(new Word(interpolate(item.text(), kube), item.line()));
            }
            return new ContainerCommand(args, false);
        }
        if (node.text().isBlank() || node.scalarType() == YamlNode.ScalarType.NULL) {
            return EMPTY;
        }
        if (kube) {
            return unknown(node.line());
        }
        List<Word> args = LaunchWords.words(new Word(interpolate(node.text(), false), node.line()));
        return args.isEmpty() ? unknown(node.line()) : new ContainerCommand(args, false);
    }

    // В Compose один $ раскрывается на машине, запускающей проект. $$ оставляет доллар процессу.
    public static String interpolate(String value, boolean kube) {
        if (kube || value.indexOf('$') < 0) {
            return value;
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char current = value.charAt(i);
            if (current == '$' && i + 1 < value.length()) {
                if (value.charAt(i + 1) == '$') {
                    i++;
                } else {
                    text.append("$?");
                    continue;
                }
            }
            text.append(current);
        }
        return text.toString();
    }

    public static ContainerCommand unknown(int line) {
        return new ContainerCommand(List.of(new Word("?", line)), false);
    }

    public boolean present() {
        return !words.isEmpty();
    }

    public int line() {
        return present() ? words.getFirst().line() : 0;
    }

    public ContainerCommand append(ContainerCommand arguments) {
        if (!present()) {
            return arguments;
        }
        if (shellForm || !arguments.present()) {
            return this;
        }
        List<Word> combined = new ArrayList<>(words);
        combined.addAll(arguments.words);
        return new ContainerCommand(combined, false);
    }

    public boolean usesShell() {
        return words.size() >= 3 && SHELLS.contains(words.getFirst().basename())
                && words.get(1).text().matches("-[elx]*c");
    }

    public String summary() {
        if (words.size() == 3 && words.getFirst().text().equals("java") && words.get(1).text().equals("-jar")
                && words.get(2).text().matches("[A-Za-z0-9_./-]{1,90}\\.jar")) {
            return "[\"java\", \"-jar\", \"" + words.get(2).text() + "\"]";
        }
        return usesShell() ? "sh -c «…java…»" : "[\"java\", …]";
    }
}
