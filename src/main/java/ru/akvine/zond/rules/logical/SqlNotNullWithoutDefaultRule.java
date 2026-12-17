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
import ru.akvine.zond.rules.files.Liquibase;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.files.TextFiles;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class SqlNotNullWithoutDefaultRule extends AbstractContextRule {
    private static final Pattern NOT_NULL = Pattern.compile("(?i)(?<!\\bis )\\bnot\\s+null\\b");
    private static final Pattern GENERATED = Pattern.compile(
            "(?i)\\b(generated|identity|serial|smallserial|bigserial|auto_increment)\\b");
    private static final Pattern DEFAULT = Pattern.compile("(?i)\\bdefault\\b");
    private static final Pattern DEFAULT_NULL = Pattern.compile("(?i)\\bdefault\\s*\\(*\\s*null\\b");

    @Override
    public String code() {
        return RuleCodes.SQL_NOT_NULL_WITHOUT_DEFAULT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует миграции (SQL и журналы Liquibase) и ищет добавление колонки NOT NULL без значения по умолчанию";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (TextFile file : context.textFiles()) {
            if (!TextFiles.isMigration(file)) {
                continue;
            }
            List<Liquibase.ChangeSet> changeSets = Liquibase.changeSets(file);
            Set<String> createdHere = new HashSet<>();
            for (SqlStatements.Statement statement : SqlStatements.of(file)) {
                DbSchema.definitionOf(statement.text()).ifPresent(table -> createdHere.add(table.table()));
                for (DbSchema.AddedColumn column : DbSchema.addedColumns(statement.text())) {
                    if (requiresBackfill(column.definition())
                            && !isNewTableForDatabase(statement, column, createdHere, changeSets)) {
                        String defaultValue = DEFAULT_NULL.matcher(column.definition()).find()
                                ? "с DEFAULT NULL" : "без DEFAULT";
                        violations.add(violation(file.path(), statement.line(),
                                "Колонка '" + column.column() + "' добавляется как NOT NULL " + defaultValue
                                        + ": если в таблице уже есть строки, миграция упадет; задайте DEFAULT либо "
                                        + "добавьте колонку без ограничения, заполните ее и только потом сделайте NOT NULL"));
                    }
                }
            }
        }
        return violations;
    }

    public boolean requiresBackfill(String definition) {
        if (!NOT_NULL.matcher(definition).find() || GENERATED.matcher(definition).find()) {
            return false;
        }
        // DEFAULT NULL так же не заполнит существующие строки, как и отсутствие DEFAULT.
        return !DEFAULT.matcher(definition).find() || DEFAULT_NULL.matcher(definition).find();
    }

    // createTable без колонок аудита, а следом наборы context="mysql" и context="postgresql" добавляют их со своим
    // типом для каждой базы: таблицу создает этот же файл, это одна доработка, и строк в таблице еще нет
    public boolean isNewTableForDatabase(SqlStatements.Statement statement, DbSchema.AddedColumn column,
                                         Set<String> createdHere, List<Liquibase.ChangeSet> changeSets) {
        Optional<Liquibase.ChangeSet> changeSet = changeSets.stream()
                .filter(candidate -> candidate.line() <= statement.line())
                .reduce((first, second) -> second);
        return changeSet.filter(found -> !found.condition().isEmpty()).isPresent()
                && createdHere.contains(column.table());
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
