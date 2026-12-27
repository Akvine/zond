package ru.akvine.zond.rules.files;

import lombok.experimental.UtilityClass;
import ru.akvine.zond.models.TextFile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Разбор Dockerfile на инструкции: FROM, RUN, USER и остальные
 */
@UtilityClass
public class Dockerfiles {
    private static final Pattern SPACES = Pattern.compile("\\s+");
    public static final String FROM = "FROM";

    private static final String COMMENT = "#";
    private static final Pattern DIRECTIVE = Pattern.compile("(?i)\\s*#\\s*(syntax|escape|check)\\s*=\\s*(\\S+)\\s*");
    private static final Set<String> HEREDOC_INSTRUCTIONS = Set.of("RUN", "COPY", "ADD");
    private static final Pattern HEREDOC = Pattern.compile("<<(-?)([\"']?)([A-Za-z0-9_./-]+)\\2(?=\\s|$|[;&|])");

    /**
     * @param keyword   имя инструкции в верхнем регистре
     * @param arguments все, что идет после имени, одной строкой
     * @param line      строка, с которой инструкция начинается
     */
    public record Instruction(String keyword, String arguments, int line) {
    }

    public record Stage(String image, String alias, int line, boolean inherited, Optional<Instruction> user) {
        public Stage withUser(Instruction replacement) {
            return new Stage(image, alias, line, inherited, Optional.of(replacement));
        }
    }

    /** FROM предыдущего этапа наследует последнюю инструкцию USER. COPY --from переносит только файлы. */
    public List<Stage> stages(TextFile file) {
        return stages(instructions(file));
    }

    public List<Stage> stages(List<Instruction> commands) {
        List<Stage> stages = new ArrayList<>();
        Map<String, Stage> named = new HashMap<>();
        Stage current = null;
        for (Instruction instruction : commands) {
            if (FROM.equals(instruction.keyword())) {
                if (current != null) {
                    stages.add(current);
                    if (!current.alias().isEmpty()) {
                        named.put(current.alias(), current);
                    }
                }
                current = stage(instruction, named);
            } else if (current != null && instruction.keyword().equals("USER")) {
                current = current.withUser(instruction);
            }
        }
        if (current != null) {
            stages.add(current);
        }
        return List.copyOf(stages);
    }

    private Stage stage(Instruction from, Map<String, Stage> named) {
        String[] parts = SPACES.split(from.arguments());
        int index = 0;
        while (index < parts.length && parts[index].startsWith("--")) {
            index++;
        }
        if (index >= parts.length || parts[index].isEmpty()) {
            return null;
        }
        String image = parts[index];
        String alias = parts.length > index + 2 && parts[index + 1].equalsIgnoreCase("AS")
                ? parts[index + 2].toLowerCase(Locale.ROOT) : "";
        Stage parent = named.get(image.toLowerCase(Locale.ROOT));
        return new Stage(image, alias, from.line(), parent != null,
                parent == null ? Optional.empty() : parent.user());
    }

    public List<Instruction> instructions(TextFile file) {
        List<Instruction> instructions = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        List<String> lines = file.lines();
        char escape = escapeCharacter(lines);
        int startLine = 0;
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index).stripTrailing();
            if (line.isBlank() || line.stripLeading().startsWith(COMMENT)) {
                continue;
            }
            if (current.isEmpty()) {
                startLine = index + 1;
                line = line.stripLeading();
            }
            int length = line.length();
            if (line.charAt(length - 1) == escape && (length == 1 || line.charAt(length - 2) != escape)) {
                current.append(line, 0, length - 1);
                continue;
            }
            current.append(line);
            add(instructions, current.toString().trim(), startLine);
            index = skipBodies(lines, index, instructions.getLast());
            current.setLength(0);
        }
        if (!current.isEmpty()) {
            add(instructions, current.toString().trim(), startLine);
        }
        return instructions;
    }

    private char escapeCharacter(List<String> lines) {
        for (String line : lines) {
            Matcher directive = DIRECTIVE.matcher(line);
            if (!directive.matches()) {
                break;
            }
            if (directive.group(1).equalsIgnoreCase("escape") && directive.group(2).equals("`")) {
                return '`';
            }
        }
        return '\\';
    }

    // Встроенное содержимое RUN/COPY/ADD может само быть Dockerfile. Забираем ровно до его маркера.
    private int skipBodies(List<String> lines, int index, Instruction instruction) {
        String text = instruction.arguments();
        if (!HEREDOC_INSTRUCTIONS.contains(instruction.keyword()) || !text.contains("<<")
                || text.startsWith("[")) {
            return index;
        }
        char quote = 0;
        Matcher marker = HEREDOC.matcher(text);
        for (int i = 0; i + 1 < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '\\' && quote != '\'') {
                i++;
            } else if (current == quote) {
                quote = 0;
            } else if (quote == 0 && (current == '\'' || current == '"')) {
                quote = current;
            } else if (quote == 0 && current == '<' && (i == 0 || text.charAt(i - 1) != '<')
                    && marker.region(i, text.length()).lookingAt()) {
                boolean stripTabs = !marker.group(1).isEmpty();
                String delimiter = marker.group(3);
                i = marker.end() - 1;
                while (++index < lines.size()) {
                    String body = lines.get(index);
                    int start = 0;
                    while (stripTabs && start < body.length() && body.charAt(start) == '\t') {
                        start++;
                    }
                    if (body.length() - start == delimiter.length() && body.startsWith(delimiter, start)) {
                        break;
                    }
                }
                if (index >= lines.size()) {
                    break;
                }
            }
        }
        return index;
    }

    /**
     * @return инструкции последнего этапа сборки, начиная с его FROM: в итоговый образ попадает только он
     */
    public List<Instruction> finalStage(List<Instruction> instructions) {
        int lastFrom = 0;
        for (int index = 0; index < instructions.size(); index++) {
            if (FROM.equals(instructions.get(index).keyword())) {
                lastFrom = index;
            }
        }
        return instructions.subList(lastFrom, instructions.size());
    }

    private void add(List<Instruction> instructions, String text, int line) {
        String[] parts = SPACES.split(text, 2);
        instructions.add(new Instruction(parts[0].toUpperCase(Locale.ROOT), parts.length > 1 ? parts[1].trim() : "", line));
    }
}
