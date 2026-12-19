package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.ExpressionIndexes;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.JpqlPaths;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Связывает функцию с физической таблицей, в том числе через псевдоним связи JPQL. */
public final class QueryIndexLookup {
    private static final Set<String> END = Set.of("order", "group", "having", "limit", "returning", "union", "select");
    private final ExpressionIndexes indexes;
    private final DbSchema schema;
    private final ProjectClasses classes;
    private final JpqlPaths paths;

    public QueryIndexLookup(ScanContext context) {
        schema = DbSchema.of(context);
        indexes = ExpressionIndexes.of(context);
        classes = ProjectClasses.of(context.sources());
        paths = new JpqlPaths(classes);
    }

    public record Column(String table, String name) {
        public String reference() {
            return table + "." + name;
        }
    }

    public boolean covers(QueryTexts.QueryText query, Column column, String function) {
        return indexes.visibleFrom(query.file()).covers(column.table(), column.name(), function);
    }

    public Optional<Column> resolve(QueryTexts.QueryText query, String masked, SqlTokens sql, String path) {
        int dot = path.indexOf('.');
        String alias = dot < 0 ? "" : path.substring(0, dot);
        String field = path.substring(dot + 1);
        if (!query.nativeSql() && !alias.isEmpty()) {
            List<JpqlPaths.Scope> scopes = JpqlPaths.Scope.split(masked);
            if (scopes.size() != 1) {
                return Optional.empty();
            }
            JpqlPaths.Scope scope = scopes.getFirst();
            scope.bindAliases(paths);
            Optional<ClassOrInterfaceDeclaration> entity = scope.alias(alias);
            if (entity.isPresent()) {
                return mapped(entity.get(), field);
            }
        }
        Optional<String> table = table(sql, alias);
        if (table.isEmpty()) {
            return Optional.empty();
        }
        String owner = table.get();
        if (!query.nativeSql()) {
            if (owner.contains(".")) {
                return Optional.empty();
            }
            // Фрагмент Spring Data без исходника сущности. Не смешиваем две одноимённые таблицы.
            if (schema.findDeclaredTable(owner).isEmpty() && schema.findDeclaredTable(owner + "s").isPresent()) {
                owner += "s";
            }
            field = EntityMapping.snakeCase(field);
        }
        return Optional.of(new Column(owner, field));
    }

    public Optional<Column> mapped(ClassOrInterfaceDeclaration entity, String field) {
        return EntityMapping.tableName(entity, classes).flatMap(table -> EntityMapping.fields(entity, classes).stream()
                .filter(mapping -> mapping.variable().getNameAsString().equals(field))
                .map(mapping -> new Column(table, mapping.column())).findFirst());
    }

    public static Optional<String> table(SqlTokens sql, String alias) {
        String found = null;
        for (int i = 0; i < sql.size(); i++) {
            if (sql.is(i, "select") && sql.depth(i) > 0 || sql.is(i, "union")) {
                return Optional.empty();
            }
            if (sql.depth(i) != 0 || !(sql.is(i, "from") || sql.is(i, "join") || sql.is(i, "update"))) {
                continue;
            }
            if (!sql.identifier(i + 1)) {
                return Optional.empty();
            }
            int end = sql.qualifiedNameEnd(i + 1);
            int next = sql.is(end + 1, "as") ? end + 2 : end + 1;
            if (alias.isEmpty() || sql.name(next).equalsIgnoreCase(alias) || sql.name(end).equalsIgnoreCase(alias)) {
                if (found != null || alias.isEmpty() && (sql.is(next, ",") || sql.is(next + 1, ","))) {
                    return Optional.empty();
                }
                found = ExpressionIndexes.qualified(sql, i + 1, end);
            }
        }
        return Optional.ofNullable(found);
    }

    public static boolean inWhere(SqlTokens sql, int offset) {
        int depth = -1;
        for (SqlTokens.Token token : sql.tokens()) {
            if (token.start() >= offset) {
                break;
            }
            if (token.depth() < depth) {
                depth = -1;
            }
            if (token.quoted()) {
                continue;
            }
            if (token.value().equals("where")) {
                depth = token.depth();
            } else if (END.contains(token.value()) && token.depth() <= depth) {
                depth = -1;
            }
        }
        return depth >= 0;
    }
}
