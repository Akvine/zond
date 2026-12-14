package ru.akvine.zond.services;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import ru.akvine.zond.models.Violation;

/**
 * Подавление находок комментариями в проверяемом коде:
 * <pre>
 *   int port = 8080; // zond:ignore jr:40        - на этой строке
 *   // zond:ignore jr:40, jr:104                 - на следующей строке
 *   // zond:ignore                               - все правила на следующей строке
 *   // zond:ignore-file jr:40                    - во всем файле
 * </pre>
 * В файлах настроек то же самое пишется после #.
 */
class Suppressions {
    // Директива должна стоять в комментарии: то же слово внутри строкового литерала подавлением не считается
    private static final Pattern DIRECTIVE =
            Pattern.compile("(?://|/\\*|^\\s*\\*|#|--|<!--).*?zond:ignore(-file)?\\b(.*)$");

    // jr:40 либо имя правила: MagicNumberRule
    private static final Pattern RULE_ID = Pattern.compile("\\b(?:[A-Za-z]+:\\d+|[A-Z]\\w*Rule)\\b");

    // Строка, на которой нет ничего, кроме комментария
    private static final Pattern COMMENT_ONLY_LINE = Pattern.compile("^\\s*(//|/\\*|\\*|#|--|<!--).*");

    // Директива без списка правил относится ко всем правилам
    private static final String ALL_RULES = "*";

    /**
     * @param wholeFile правила, подавленные во всем файле
     * @param byLine    правила, подавленные на отдельных строках
     */
    private record FileSuppressions(Set<String> wholeFile, Map<Integer, Set<String>> byLine) {}

    private final Map<Path, FileSuppressions> cache = new HashMap<>();

    public boolean isSuppressed(Violation violation) {
        FileSuppressions suppressions = cache.computeIfAbsent(violation.file(), this::read);
        return matches(suppressions.wholeFile(), violation)
                || matches(suppressions.byLine().getOrDefault(violation.line(), Set.of()), violation);
    }

    private boolean matches(Set<String> rules, Violation violation) {
        return rules.contains(ALL_RULES)
                || rules.contains(violation.ruleCode())
                || rules.contains(violation.ruleName())
                || (!rules.isEmpty() && rules.contains("Check" + violation.ruleName()));
    }

    private FileSuppressions read(Path file) {
        Set<String> wholeFile = new HashSet<>();
        Map<Integer, Set<String>> byLine = new HashMap<>();

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            int number = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                number++;
                if (!line.contains("zond:ignore")) {
                    continue;
                }
                Matcher directive = DIRECTIVE.matcher(line);
                if (!directive.find()) {
                    continue;
                }
                Set<String> rules = parseRules(directive.group(2));
                if (directive.group(1) != null) {
                    wholeFile.addAll(rules);
                    continue;
                }
                // Отдельный комментарий относится и к следующей строке.
                byLine.computeIfAbsent(number, key -> new HashSet<>()).addAll(rules);
                if (COMMENT_ONLY_LINE.matcher(line).matches()) {
                    byLine.computeIfAbsent(number + 1, key -> new HashSet<>()).addAll(rules);
                }
            }
        } catch (IOException | RuntimeException exception) {
            // При неполном чтении не применяем даже уже найденные директивы.
            return new FileSuppressions(Set.of(), Map.of());
        }
        return new FileSuppressions(wholeFile, byLine);
    }

    // После директивы может идти пояснение - правилами считаем только то, что на них похоже
    private Set<String> parseRules(String text) {
        Set<String> rules = new HashSet<>();
        Matcher matcher = RULE_ID.matcher(text);
        while (matcher.find()) {
            rules.add(matcher.group());
        }
        return rules.isEmpty() ? Set.of(ALL_RULES) : rules;
    }
}
