package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.Liquibase;
import ru.akvine.zond.rules.files.MigrationCursor;
import ru.akvine.zond.rules.files.PostgresMigrations;
import ru.akvine.zond.rules.files.PostgresTransaction;

import java.util.regex.Pattern;

/** Различает транзакции SQL, границы Liquibase и отдельные операторы вне транзакции. */
public final class PostgresIndexes {
    private static final Pattern CONCURRENT = Pattern.compile(
            "(?i)^(?:(?:create (?:unique )?|drop )index|reindex(?: \\([^)]*\\))? (?:index|table|schema|database|system)) concurrently\\b.*");
    private static final Pattern OPT_OUT = Pattern.compile(
            "(?i)\\s(?:runInTransaction\\s*:\\s*['\"]?false['\"]?(?:\\s|$)|runWith\\s*:\\s*(?!jdbc\\b)\\w+)");

    private final PostgresMigrations application;
    private MigrationCursor active;
    private PostgresMigrations dialect;
    private int changeSet;
    private boolean explicit;
    private boolean automatic;

    public PostgresIndexes(boolean postgres) {
        application = postgres ? PostgresMigrations.POSTGRES : PostgresMigrations.UNKNOWN;
    }

    public boolean postgres(TextFile file, MigrationCursor cursor) {
        if (active != cursor || changeSet != cursor.boundaryLine()) {
            active = cursor;
            changeSet = cursor.boundaryLine();
            dialect = application.forFile(file).forChangeSet(file, cursor);
            explicit = false;
            automatic = changeSet > 0 && file.type() == TextFileType.SQL && Liquibase.isFormattedSql(file)
                    && !OPT_OUT.matcher(file.lines().get(changeSet - 1)).find();
        }
        return dialect == PostgresMigrations.POSTGRES;
    }

    public boolean invalidTransaction(String command) {
        if (PostgresTransaction.starts(command)) {
            explicit = true;
        } else if (PostgresTransaction.ends(command)) {
            explicit = PostgresTransaction.chained(command);
            automatic = false;
        }
        return (explicit || automatic) && CONCURRENT.matcher(command).matches();
    }
}
