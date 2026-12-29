package ru.akvine.zond.rules.support.privacy;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Построчные форматы. Ключ отделяется до разбора кавычек, поэтому знак равенства в значении сохраняется. */
public final class PrivateDataLines {
    private static final Pattern ENTRY = Pattern.compile(
            "(?iu)^\\s*(?:(?:export|set|readonly)\\s+)?(?:\\$env:)?[\"']?([\\p{L}\\d_.-]{1,160})[\"']?\\s*[:=]\\s*(.*)$");
    private static final Pattern ARGUMENT = Pattern.compile(
            "(?iu)(?:^|\\s)(?:-D|--)([\\p{L}\\d._-]{1,128})=(\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s]+)");
    private static final Pattern NETRC = Pattern.compile("(?:^|\\s)password\\s+(\\S+)");
    private static final Pattern NPM_REGISTRY = Pattern.compile(
            "(?i)^(?://[^\\s=]+:)?(_authToken|_auth|_password)\\h*=\\h*(.*)$");
    private static final Set<String> SCRIPT = Set.of("sh", "bat", "cmd", "ps1", "kts", "gradle");
    private static final Pattern VARIABLE = Pattern.compile("^variable\\s+\"([^\"\\s]{1,160})\"\\s*\\{(.*)$");
    private static final Pattern HCL_LITERAL = Pattern.compile("^-?[0-9]{1,30}$|^\"(?:[^\"\\\\]++|\\\\.)*+\"\\s*}?$");
    private static final int MAX_LINE = 262_144;
    private final SensitiveFindings findings;
    private final String name;
    private final boolean allowSettings;
    private final boolean script;
    private final PrivateTable table;
    private final boolean shell;
    private final boolean terraform;
    private String variable = "";

    public PrivateDataLines(SensitiveFindings findings, String name, boolean allowSettings) {
        this.findings = findings;
        this.name = name.toLowerCase(Locale.ROOT);
        this.allowSettings = allowSettings;
        this.script = SCRIPT.contains(this.name.substring(this.name.lastIndexOf('.') + 1));
        this.table = this.name.endsWith(".csv") || this.name.endsWith(".tsv")
                ? new PrivateTable(findings, this.name.endsWith(".tsv")) : null;
        shell = script || this.name.equals(".env") || this.name.startsWith(".env.") || this.name.endsWith(".env");
        terraform = this.name.endsWith(".tf") || this.name.endsWith(".tfvars");
    }

    public void read(List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            accept(i + 1, lines.get(i));
        }
        finish();
    }

    public void finish() {
        if (table != null) {
            table.finish();
        }
    }

    public void accept(int number, String original) {
        if (table != null) {
            table.accept(number, original);
            return;
        }
        String line = original.strip();
        if (number == 1 && line.startsWith("\uFEFF")) {
            line = line.substring(1);
        }
        if (line.isEmpty() || line.length() > MAX_LINE) {
            return;
        }
        if (terraform) {
            Matcher declaration = VARIABLE.matcher(line);
            if (declaration.matches()) {
                variable = declaration.group(1);
                line = declaration.group(2).strip();
            }
            if (line.startsWith("}")) {
                variable = "";
            }
        }
        if (name.equals(".npmrc") && allowSettings) {
            Matcher setting = NPM_REGISTRY.matcher(line);
            if (setting.matches()) {
                findings.value(number, "token", removeComment(setting.group(2)), true, false);
                return;
            }
        }
        if (line.startsWith("#") || line.startsWith("//") || line.startsWith(";") || line.startsWith("-- ")) {
            findings.content(number, line, true, true);
            return;
        }
        if (allowSettings) {
            Matcher setting = ENTRY.matcher(line);
            if (setting.matches()) {
                String key = setting.group(1);
                String value = removeComment(setting.group(2));
                if (key.equalsIgnoreCase("Cookie") || key.equalsIgnoreCase("Set-Cookie")) {
                    findings.content(number, line, false, true);
                    return;
                }
                if (terraform) {
                    if (key.equals("default") && !variable.isEmpty()) {
                        key = variable;
                    }
                    if (!HCL_LITERAL.matcher(value).matches()) {
                        findings.content(number, value, false, true);
                        return;
                    }
                    if (value.endsWith("}")) {
                        value = value.substring(0, value.length() - 1).strip();
                        variable = "";
                    }
                }
                if (script && (value.startsWith("$") && !value.startsWith("${") || value.startsWith("System.")
                        || value.startsWith("project.") || value.startsWith("providers.") || value.startsWith("findProperty("))) {
                    findings.content(number, value, false, true);
                } else {
                    findings.value(number, key, shell ? CredentialValues.shell(value) : value, true, false);
                }
                return;
            }
            if (name.equals(".netrc")) {
                Matcher netrc = NETRC.matcher(line);
                if (netrc.find()) {
                    findings.value(number, "password", netrc.group(1), true, false);
                }
            }
        }
        boolean assigned = false;
        if (line.contains("-D") || line.contains("--")) {
            Matcher argument = ARGUMENT.matcher(line);
            while (argument.find()) {
                findings.value(number, argument.group(1), CredentialValues.shell(argument.group(2)), true, false);
                assigned |= CredentialValues.secretKey(argument.group(1));
            }
        }
        findings.content(number, line, false, true, !assigned);
    }

    public static String removeComment(String value) {
        char quote = 0;
        for (int index = 0; index < value.length(); index++) {
            char next = value.charAt(index);
            if (next == '\\') {
                index++;
            } else if (quote == 0 && (next == '"' || next == '\'')) {
                quote = next;
            } else if (quote != 0 && next == quote) {
                quote = 0;
            } else if (quote == 0 && (next == '#' || next == ';')
                    && (index == 0 || Character.isWhitespace(value.charAt(index - 1)))) {
                return value.substring(0, index).stripTrailing();
            }
        }
        return value;
    }
}
