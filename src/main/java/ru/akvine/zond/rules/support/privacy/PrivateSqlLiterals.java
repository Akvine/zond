package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** Связывает простые значения INSERT и UPDATE со столбцами, сохраняя порядок и границы выражений. */
public final class PrivateSqlLiterals {
    private static final Pattern CANDIDATE = Pattern.compile(
            "(?iu)@|pass|pwd|token|key|secret|credential|card|cvv|phone|mobile|pan\\b|passport|"
                    + "snils|iban|social.?security|\\binn\\b|ssn|identified|bearer|://|-----BEGIN|ghp_|glpat-"
                    + "|пароль|телефон|снилс|паспорт|токен|email|xox[baprs]-|github_pat_|eyJ|AIza|_live_");
    private final SensitiveFindings findings;
    private final ConvertedColumns columns;
    private int[] lineBreaks = new int[0];

    public PrivateSqlLiterals(SensitiveFindings findings, ConvertedColumns columns) {
        this.findings = findings;
        this.columns = columns;
    }

    public void read(List<String> lines) {
        if (lines.stream().noneMatch(line -> CANDIDATE.matcher(line).find())) {
            return;
        }
        List<SqlStatements.Statement> statements = SqlStatements.withLines(lines,
                (number, comment) -> findings.content(number, comment, true, true));
        for (SqlStatements.Statement statement : statements) {
            if (CANDIDATE.matcher(statement.text()).find()) {
                inspect(statement.text(), statement.line());
            }
        }
    }

    public void inspect(String sql, int line) {
        lineBreaks = lineBreaks(sql);
        SqlTokens tokens = SqlTokens.parse(sql);
        int start = tokens.command();
        if (tokens.is(start, "insert")) {
            int open = tokens.find(start + 1, 0, "(");
            int close = tokens.close(open);
            if (open >= 0 && close > open && tokens.is(close + 1, "values")) {
                insert(sql, line, tokens, open, close);
            }
        }
        if (tokens.is(start, "update")) {
            int set = tokens.find(start + 1, 0, "set");
            for (int i = set + 1; set >= 0 && tokens.has(i) && !tokens.is(i, "where"); i++) {
                if (tokens.depth(i) == 0 && tokens.identifier(i) && tokens.is(i + 1, "=")
                        && (!tokens.has(i + 3) || tokens.is(i + 3, ",") || tokens.is(i + 3, "where"))) {
                    literal(sql, line, tokens, i + 2, tokens.name(i));
                }
            }
        }
        if ((tokens.is(start, "alter") || tokens.is(start, "create"))
                && (tokens.is(start + 1, "user") || tokens.is(start + 1, "role"))) {
            for (int i = start + 3; i < tokens.size(); i++) {
                if (tokens.is(i, "password") || tokens.is(i, "by") && tokens.is(i - 1, "identified")) {
                    int at = tokens.is(i + 1, "=") ? i + 2 : i + 1;
                    if (tokens.has(at) && sql.charAt(tokens.tokens().get(at).start()) == '"') {
                        int offset = tokens.tokens().get(at).start();
                        findings.value(position(line, offset), "password", tokens.tokens().get(at).value(), true, false);
                    } else {
                        literal(sql, line, tokens, at, "password");
                    }
                }
            }
        }
        for (SqlTokens.Token token : tokens.tokens()) {
            if (sql.charAt(token.start()) == '\'') {
                int end = SqlLexer.quotedEnd(sql, token.start(), '\'');
                if (end > token.start() + 1) {
                    String text = sql.substring(token.start() + 1, end - 1);
                    if (JavaPrivateData.interesting(text)) {
                        findings.content(position(line, token.start()), text, false, true);
                    }
                }
            }
        }
        if (tokens.size() == 0 || sql.contains("$$")) {
            findings.content(line, sql, false, true, false);
        }
    }

    public static int[] lineBreaks(String sql) {
        if (sql.indexOf('\n') < 0) {
            return new int[0];
        }
        return java.util.stream.IntStream.range(0, sql.length()).filter(index -> sql.charAt(index) == '\n').toArray();
    }

    public int position(int first, int offset) {
        int index = Arrays.binarySearch(lineBreaks, offset);
        return first + (index < 0 ? -index - 1 : index);
    }

    public void insert(String sql, int line, SqlTokens tokens, int open, int close) {
        List<String> columns = new ArrayList<>();
        for (int i = open + 1; i < close; i += 2) {
            if (!tokens.identifier(i) || i + 1 < close && !tokens.is(i + 1, ",")) {
                return;
            }
            columns.add(tokens.name(i));
        }
        int row = close + 2;
        while (tokens.is(row, "(")) {
            int end = tokens.close(row);
            if (end < 0) {
                return;
            }
            int begin = row + 1;
            List<Integer> literals = new ArrayList<>();
            for (int i = begin; i <= end; i++) {
                if (i == end || tokens.depth(i) == 1 && tokens.is(i, ",")) {
                    literals.add(i == begin + 1 ? begin : -1);
                    begin = i + 1;
                }
            }
            if (literals.size() == columns.size()) {
                for (int i = 0; i < columns.size(); i++) {
                    literal(sql, line, tokens, literals.get(i), columns.get(i));
                }
            }
            if (!tokens.is(end + 1, ",")) {
                return;
            }
            row = end + 2;
        }
    }

    public void literal(String sql, int line, SqlTokens tokens, int index, String key) {
        if (!tokens.has(index)) {
            return;
        }
        int start = tokens.tokens().get(index).start();
        if (sql.charAt(start) == '\'') {
            int end = SqlLexer.quotedEnd(sql, start, '\'');
            if (end > start) {
                String value = sql.substring(start + 1, end - 1).replace("''", "'");
                boolean protectedColumn = converted(tokens, key, value);
                findings.value(position(line, start), key, value, !protectedColumn, false);
            }
        } else if (Character.isDigit(sql.charAt(start))) {
            findings.value(position(line, start), key, tokens.name(index), true, false);
        }
    }

    public boolean converted(SqlTokens tokens, String key, String value) {
        int command = tokens.command();
        int first = tokens.is(command, "update") ? command + 1 : command + 2;
        if (!(tokens.is(command, "update") || tokens.is(command, "insert") && tokens.is(command + 1, "into"))
                || !tokens.identifier(first)) {
            return false;
        }
        int last = tokens.qualifiedNameEnd(first);
        String schema = last == first ? "" : tokens.name(last - 2);
        return columns.likelyProtected(schema, tokens.name(last), key, value);
    }
}
