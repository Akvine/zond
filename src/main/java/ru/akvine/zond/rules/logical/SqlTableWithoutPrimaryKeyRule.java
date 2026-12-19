package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.MigrationPlan;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.support.MigrationHistory;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SqlTokens;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class SqlTableWithoutPrimaryKeyRule extends AbstractContextRule {
    // Аналитические базы задают ключ иначе: UNIQUE KEY(id) / DUPLICATE KEY / AGGREGATE KEY у Doris и StarRocks,
    // ENGINE = MergeTree ORDER BY ... у ClickHouse. Первичного ключа в смысле OLTP у таких таблиц не бывает
    private static final Pattern OWN_KEY_MODEL = Pattern.compile(
            "(?i)\\b(unique|duplicate|aggregate)\\s+key\\s*\\(|\\bengine\\s*=\\s*\\w*mergetree");
    private static final Pattern WRITE_TARGET = Pattern.compile(
            "(?i)^(insert into|insert ignore into|replace into|merge into|update|delete from|truncate(?: table)?|copy) ([^\\s(]+)");
    private static final Pattern DUMMY_VALUES = Pattern.compile(
            "(?i)\\s*(?:\\(\\s*dummy\\s*\\)\\s*)?values\\s*\\(\\s*'X'\\s*\\)");
    private static final String STATEMENT_END = ";";
    // Ищем конец оператора не дальше этого числа строк
    private static final int MAX_STATEMENT_LINES = 300;

    @Override
    public String code() {
        return RuleCodes.SQL_TABLE_WITHOUT_PRIMARY_KEY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует миграции (SQL и журналы Liquibase) и ищет таблицы, у которых нет первичного ключа";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        Map<Path, TextFile> files = context.textFiles().stream()
                .collect(Collectors.toMap(TextFile::path, Function.identity(), (first, second) -> first));
        List<Violation> violations = new ArrayList<>();
        // Смотрим на итог всех миграций: ключ могли добавить отдельной командой позже
        DbSchema schema = DbSchema.of(context);
        Set<String> constantTables = constantRowTables(schema);
        if (!constantTables.isEmpty()) {
            removeApplicationWrites(context, constantTables);
        }
        for (DbSchema.Table table : schema.tables()) {
            // У таблицы-связки многие-ко-многим строку определяет пара внешних ключей: отдельный ключ ей не обязателен
            // Уникальный индекс на обязательной колонке определяет строку так же, как первичный ключ
            if (table.hasPrimaryKey() || table.hasUniqueKey() || table.isOpaque() || table.isLinkTable()
                    || table.columns().isEmpty() || constantTables.contains(table.name())
                    || hasOwnKeyModel(files.get(table.file()), table.line())) {
                continue;
            }
            violations.add(violation(table.file(), table.line(),
                    "У таблицы '" + table.name() + "' нет первичного ключа. Возможны полные дубликаты строк,"
                            + " которые трудно обновить или удалить по отдельности. Проверьте необходимость ключа"));
        }
        return MigrationHistory.soften(context, violations);
    }

    /** Проверяем и записи, сделанные после старта приложения, когда миграции уже применены. */
    public void removeApplicationWrites(ScanContext context, Set<String> constantTables) {
        for (SqlSources.Query query : SqlSources.of(context)) {
            if (!query.nativeSql()) {
                continue;
            }
            SqlTokens sql = SqlTokens.parse(query.text());
            int command = sql.command();
            if (!(sql.is(command, "insert") || sql.is(command, "update") || sql.is(command, "delete"))) {
                continue;
            }
            int target = command + 1;
            if (sql.is(target, "into") || sql.is(target, "from")) {
                target++;
            }
            if (sql.identifier(target)) {
                constantTables.remove(sql.name(sql.qualifiedNameEnd(target)));
            }
        }
    }

    /** Аналог DUAL содержит одну строку DUMMY = 'X'. При других записях в эту таблицу ключ снова важен. */
    public Set<String> constantRowTables(DbSchema schema) {
        Map<String, DbSchema.Table> candidates = schema.tables().stream()
                .filter(table -> table.columns().size() == 1)
                .filter(table -> table.findDeclaredColumn("dummy")
                        .filter(column -> !column.references() && Integer.valueOf(1).equals(column.length())).isPresent())
                .collect(Collectors.toMap(DbSchema.Table::name, Function.identity()));
        if (candidates.isEmpty()) {
            return Set.of();
        }
        Set<String> constants = new HashSet<>();
        for (MigrationPlan.Script script : schema.scripts()) {
            TextFile file = script.file();
            List<SqlStatements.Statement> statements = script.statements();
            for (int index = 0; index < statements.size(); index++) {
                String sql = statements.get(index).text();
                Matcher write = WRITE_TARGET.matcher(sql);
                if (!write.find()) {
                    continue;
                }
                String name = DbSchema.name(write.group(2));
                DbSchema.Table table = candidates.remove(name);
                if (table == null) {
                    // При второй записи кандидат уже был удалён. Снимаем ранее выданное исключение.
                    constants.remove(name);
                    continue;
                }
                if (index > 0 && file.path().equals(table.file()) && write.group(1).equalsIgnoreCase("insert into")
                        && DUMMY_VALUES.matcher(sql).region(write.end(), sql.length()).matches()
                        && followsCreation(table, statements.get(index - 1))) {
                    constants.add(name);
                }
            }
        }
        return constants;
    }

    public boolean followsCreation(DbSchema.Table table, SqlStatements.Statement previous) {
        return previous.line() == table.line() && DbSchema.definitionOf(previous.text())
                .map(DbSchema.Definition::table).filter(table.name()::equals).isPresent();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Текст CREATE TABLE от его строки до точки с запятой
    public boolean hasOwnKeyModel(TextFile file, int line) {
        if (file == null || line < 1 || line > file.lines().size()) {
            return false;
        }
        StringBuilder statement = new StringBuilder();
        for (int index = line - 1; index < file.lines().size() && index < line - 1 + MAX_STATEMENT_LINES; index++) {
            String text = file.lines().get(index);
            statement.append(text).append('\n');
            if (text.contains(STATEMENT_END)) {
                break;
            }
        }
        return OWN_KEY_MODEL.matcher(statement).find();
    }
}
