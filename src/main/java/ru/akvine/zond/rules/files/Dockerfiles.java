package ru.akvine.zond.rules.files;

import lombok.experimental.UtilityClass;
import ru.akvine.zond.models.TextFile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Разбор Dockerfile на инструкции: FROM, RUN, USER и остальные
 */
@UtilityClass
public class Dockerfiles {
    private static final Pattern SPACES = Pattern.compile("\\s+");
    public static final String FROM = "FROM";

    private static final String COMMENT = "#";
    private static final String CONTINUATION = "\\";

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
        List<Stage> stages = new ArrayList<>();
        Map<String, Stage> named = new HashMap<>();
        Stage current = null;
        for (Instruction instruction : instructions(file)) {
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
        int startLine = 0;
        for (int index = 0; index < file.lines().size(); index++) {
            String line = file.lines().get(index).trim();
            if (line.isEmpty() || line.startsWith(COMMENT)) {
                continue;
            }
            if (current.isEmpty()) {
                startLine = index + 1;
            }
            // Инструкция продолжается на следующей строке, если текущая кончается обратной косой чертой
            boolean continues = line.endsWith(CONTINUATION);
            current.append(continues ? line.substring(0, line.length() - 1) : line).append(' ');
            if (!continues) {
                add(instructions, current.toString().trim(), startLine);
                current.setLength(0);
            }
        }
        if (!current.isEmpty()) {
            add(instructions, current.toString().trim(), startLine);
        }
        return instructions;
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
