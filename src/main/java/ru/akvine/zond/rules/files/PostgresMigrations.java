package ru.akvine.zond.rules.files;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Область действия средств PostgreSQL с учётом dbms конкретного набора изменений. */
public enum PostgresMigrations {
    POSTGRES, OTHER, UNKNOWN;

    private static final Pattern DBMS = Pattern.compile(
            "(?i)\\sdbms:\\s*(?:\"([^\"]*)\"|'([^']*)'|([!\\w-]+(?:\\s*,\\s*[!\\w-]+)*))(?=\\s|$)");
    private static final Pattern JDBC = Pattern.compile("jdbc:(?:oracle|mysql|mariadb|h2|sqlserver|db2|hsqldb|sqlite|derby):");

    public static PostgresMigrations application(ScanContext context) {
        boolean other = false;
        for (ConfigFile file : context.configFiles()) {
            for (ConfigProperty property : file.properties()) {
                String value = property.value().toLowerCase(Locale.ROOT);
                if (value.contains("jdbc:postgresql:") || value.contains("r2dbc:postgresql:")) {
                    return POSTGRES;
                }
                other |= JDBC.matcher(value).find();
            }
        }
        boolean driver = context.textFiles().stream()
                .filter(file -> file.type() != TextFileType.SQL)
                .flatMap(file -> file.lines().stream())
                .anyMatch(line -> line.contains("org.postgresql"));
        if (driver) {
            return POSTGRES;
        }
        return other ? OTHER : UNKNOWN;
    }

    public PostgresMigrations forFile(TextFile file) {
        Optional<String> dialect = SqlDialects.of(file.path());
        if (dialect.isEmpty()) {
            return this;
        }
        return SqlDialects.POSTGRES.equals(dialect.get()) ? POSTGRES : OTHER;
    }

    public PostgresMigrations forChangeSet(TextFile file, MigrationCursor cursor) {
        int line = cursor.boundaryLine();
        if (line == 0 || file.type() != TextFileType.SQL) {
            return this;
        }
        Matcher dbms = DBMS.matcher(file.lines().get(line - 1));
        if (!dbms.find()) {
            return this;
        }
        String raw = dbms.group(1) != null ? dbms.group(1) : dbms.group(2) != null ? dbms.group(2) : dbms.group(3);
        boolean include = false;
        boolean postgres = false;
        for (String item : raw.toLowerCase(Locale.ROOT).split(",")) {
            String name = item.trim();
            if (name.isBlank() || name.contains("$")) {
                return this;
            }
            if (name.equals("none") || name.equals("!postgresql") || name.equals("!postgres")) {
                return OTHER;
            }
            if (!name.startsWith("!") && !name.equals("all")) {
                include = true;
                postgres |= name.equals("postgresql") || name.equals("postgres");
            }
        }
        if (postgres) {
            return POSTGRES;
        }
        return include ? OTHER : this;
    }
}
