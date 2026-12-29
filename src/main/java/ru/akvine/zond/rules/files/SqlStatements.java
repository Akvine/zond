package ru.akvine.zond.rules.files;

import lombok.experimental.UtilityClass;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.support.SqlLexer;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

/**
 * Разбор миграции на отдельные команды SQL. Комментарии отбрасываются, точка с запятой внутри строк
 * и внутри тела функции ($$ ... $$) команду не завершает.
 */
@UtilityClass
public class SqlStatements {
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final String LINE_COMMENT = "--";
    private static final String HASH_COMMENT = "#";
    private static final String BLOCK_COMMENT_START = "/*";
    private static final String BLOCK_COMMENT_END = "*/";
    // --changeset author:id в SQL-журнале Liquibase и GO в скриптах SQL Server
    private static final Pattern BATCH_SEPARATOR =
            Pattern.compile("^\\s*(--\\s*changeset\\b.*|go\\s*)$", Pattern.CASE_INSENSITIVE);

    /**
     * @param text команда без комментариев. Обычный разбор сводит пробельные символы к одному пробелу.
     * @param line строка, с которой команда начинается
     */
    public record Statement(String text, int line) {
    }

    /**
     * @return команды миграции: из SQL-файла как есть, из журнала Liquibase - в переводе на SQL
     */
    public List<Statement> of(TextFile file) {
        if (!TextFiles.isMigration(file)) {
            return List.of();
        }
        return file.type() == TextFileType.SQL ? parse(file.lines()) : Liquibase.statements(file);
    }

    public List<Statement> parse(List<String> lines) {
        return parse(lines, null);
    }

    /** Директивы Liquibase учитываются только за пределами строк, комментариев и тела функции. */
    public List<Statement> parse(List<String> lines, IntConsumer onChangeSet) {
        return parse(lines, onChangeSet, false, null);
    }

    /** Сохраняет физические строки литералов и передаёт однострочные комментарии отдельно от исполняемого SQL. */
    public List<Statement> withLines(List<String> lines, BiConsumer<Integer, String> comments) {
        return parse(lines, null, true, comments);
    }

    public List<Statement> parse(List<String> lines, IntConsumer onChangeSet, boolean preserveLines,
                                  BiConsumer<Integer, String> comments) {
        List<Statement> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        ScriptCursor cursor = new ScriptCursor();
        int startLine = 0;
        for (int lineIndex = 0; lineIndex < lines.size(); lineIndex++) {
            String line = lines.get(lineIndex);
            if (lineIndex == 0 && line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            if (cursor.inSql() && BATCH_SEPARATOR.matcher(line).matches()) {
                add(statements, current, startLine, preserveLines);
                if (onChangeSet != null && line.stripLeading().startsWith(LINE_COMMENT)) {
                    onChangeSet.accept(lineIndex + 1);
                }
                continue;
            }
            // В PostgreSQL # внутри выражения является оператором. Учитываем комментарий MySQL в начале строки.
            if (cursor.inSql() && line.stripLeading().startsWith(HASH_COMMENT)) {
                if (comments != null) {
                    comments.accept(lineIndex + 1, line);
                }
                if (preserveLines && !current.isEmpty()) {
                    current.append('\n');
                }
                continue;
            }
            for (int index = 0; index < line.length(); index++) {
                char symbol = line.charAt(index);
                if (cursor.inSql() && symbol == ';') {
                    add(statements, current, startLine, preserveLines);
                    continue;
                }
                if (cursor.inSql() && line.startsWith(LINE_COMMENT, index)) {
                    if (comments != null) {
                        comments.accept(lineIndex + 1, line.substring(index));
                    }
                    break;
                }
                if (cursor.inSql() && current.isEmpty()) {
                    if (Character.isWhitespace(symbol)) {
                        continue;
                    }
                    startLine = lineIndex + 1;
                }
                index = cursor.consume(line, index, current);
            }
            if (!current.isEmpty()) {
                current.append(preserveLines ? '\n' : ' ');
            }
        }
        add(statements, current, startLine, preserveLines);
        return statements;
    }

    /** Лексическое состояние между строками. Только верхний уровень содержит разделители команд. */
    public static final class ScriptCursor {
        private int commentDepth;
        private char quote;
        private String dollarTag;

        public boolean inSql() {
            return commentDepth == 0 && quote == 0 && dollarTag == null;
        }

        public int consume(String line, int index, StringBuilder current) {
            if (commentDepth > 0) {
                if (line.startsWith(BLOCK_COMMENT_END, index)) {
                    commentDepth--;
                    return index + 1;
                }
                if (line.startsWith(BLOCK_COMMENT_START, index)) {
                    commentDepth++;
                    return index + 1;
                }
                return index;
            }
            if (dollarTag != null) {
                if (line.startsWith(dollarTag, index)) {
                    current.append(dollarTag);
                    int end = index + dollarTag.length() - 1;
                    dollarTag = null;
                    return end;
                }
                current.append(line.charAt(index));
                return index;
            }
            char symbol = line.charAt(index);
            if (quote != 0) {
                current.append(symbol);
                if (symbol == quote) {
                    if (index + 1 < line.length() && line.charAt(index + 1) == quote) {
                        current.append(quote);
                        return index + 1;
                    }
                    quote = 0;
                } else if (symbol == '\\' && quote == '\'' && index + 1 < line.length()) {
                    current.append(line.charAt(index + 1));
                    return index + 1;
                }
                return index;
            }
            if (line.startsWith(BLOCK_COMMENT_START, index)) {
                commentDepth = 1;
                // CREATE/* пояснение */TABLE должно остаться двумя словами.
                if (!current.isEmpty()) {
                    current.append(' ');
                }
                return index + 1;
            }
            if (symbol == '$' && (index == 0 || !SqlLexer.word(line.charAt(index - 1)))) {
                dollarTag = SqlLexer.dollarDelimiter(line, index);
                if (dollarTag != null) {
                    current.append(dollarTag);
                    return index + dollarTag.length() - 1;
                }
            } else if (symbol == '\'' || symbol == '"' || symbol == '`' || symbol == '[') {
                quote = symbol == '[' ? ']' : symbol;
            }
            current.append(symbol);
            return index;
        }
    }

    public void add(List<Statement> statements, StringBuilder current, int line, boolean preserveLines) {
        String text = preserveLines ? current.toString().stripTrailing() : SPACES.matcher(current.toString().trim()).replaceAll(" ");
        if (!text.isEmpty()) {
            statements.add(new Statement(text, line));
        }
        current.setLength(0);
    }
}
