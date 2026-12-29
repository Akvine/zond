package ru.akvine.zond.rules.support.privacy;

import java.util.ArrayList;
import java.util.List;

/** CSV и TSV читаются по одной записи. В кавычках допустимы разделители, двойные кавычки и переносы строк. */
public final class PrivateTable {
    private static final int MAX_COLUMNS = 512;
    private static final int MAX_CHARS = 262_144;
    private static final int MAX_LINES = 256;

    public record Cell(String text, int line) {
    }

    private final SensitiveFindings findings;
    private final List<Cell> row = new ArrayList<>();
    private final StringBuilder field = new StringBuilder();
    private List<String> columns;
    private char separator;
    private boolean quoted;
    private int start;
    private int fieldLine;
    private int chars;

    public PrivateTable(SensitiveFindings findings, boolean tab) {
        this.findings = findings;
        this.separator = tab ? '\t' : 0;
    }

    public void accept(int number, String original) {
        String line = number == 1 && original.startsWith("\uFEFF") ? original.substring(1) : original;
        if (!quoted && line.isBlank()) {
            return;
        }
        if (chars + line.length() > MAX_CHARS || quoted && number - start > MAX_LINES) {
            finish();
            if (line.length() > MAX_CHARS) {
                return;
            }
        }
        if (!quoted) {
            start = number;
            fieldLine = number;
            if (separator == 0) {
                separator = delimiter(line);
            }
        } else {
            field.append('\n');
        }
        chars += line.length();
        for (int i = 0; i < line.length(); i++) {
            char next = line.charAt(i);
            if (next == '"' && (quoted || field.isEmpty())) {
                if (quoted && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else {
                    quoted = !quoted;
                }
            } else if (next == separator && !quoted) {
                endField();
                if (row.size() >= MAX_COLUMNS) {
                    finish();
                    return;
                }
                fieldLine = number;
            } else {
                field.append(next);
            }
        }
        if (!quoted) {
            endField();
            process();
            clear();
        }
    }

    public void endField() {
        row.add(new Cell(field.toString().strip(), fieldLine));
        field.setLength(0);
    }

    public void process() {
        if (columns == null) {
            boolean labelled = row.stream().anyMatch(cell -> CredentialValues.secretKey(cell.text())
                    || PersonalData.named(cell.text()) != null);
            columns = labelled ? row.stream().map(Cell::text).toList() : List.of();
            if (labelled) {
                return;
            }
        }
        for (int index = 0; index < row.size(); index++) {
            Cell cell = row.get(index);
            if (row.size() == columns.size()) {
                findings.value(cell.line(), columns.get(index), cell.text(), true, false);
            } else {
                findings.content(cell.line(), cell.text(), false, true);
            }
        }
    }

    /** Неполная строка не доказывает соответствие колонок. Проверяются только самодостаточные признаки. */
    public void finish() {
        for (Cell cell : row) {
            findings.content(cell.line(), cell.text(), false, true);
        }
        if (!field.isEmpty()) {
            findings.content(fieldLine, field.toString(), false, true);
        }
        clear();
    }

    public void clear() {
        row.clear();
        field.setLength(0);
        quoted = false;
        chars = 0;
    }

    public static char delimiter(String line) {
        boolean inside = false;
        int commas = 0;
        int semicolons = 0;
        for (int i = 0; i < line.length(); i++) {
            char next = line.charAt(i);
            if (next == '"') {
                inside = !inside;
            } else if (!inside && next == ';') {
                semicolons++;
            } else if (!inside && next == ',') {
                commas++;
            }
        }
        return semicolons > commas ? ';' : ',';
    }
}
