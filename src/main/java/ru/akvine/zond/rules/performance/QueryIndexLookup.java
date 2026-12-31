package ru.akvine.zond.rules.performance;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.ExpressionIndexes;
import ru.akvine.zond.rules.files.IndexFilter;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.JpqlPaths;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.Set;

/** Связывает условия с физическими таблицами модуля и действующими индексами по выражениям. */
public final class QueryIndexLookup {
    private final ExpressionIndexes indexes;
    private final DbSchema schema;
    private final EntityColumns entities;
    private final JpqlPaths paths;

    public QueryIndexLookup(ScanContext context) {
        schema = DbSchema.of(context);
        indexes = ExpressionIndexes.of(context);
        ProjectClasses classes = ProjectClasses.of(context.sources());
        entities = new EntityColumns(classes);
        paths = new JpqlPaths(classes);
    }

    public IndexRelations relations(QueryTexts.QueryText query, SqlTokens sql) {
        return new IndexRelations(query, sql, schema.visibleFrom(query.file()), entities, paths);
    }

    public boolean expressionIndex(QueryTexts.QueryText query, IndexRelations.Column column, String function,
                                   Set<IndexFilter.Fact> facts) {
        String table = column.relation().owner();
        String name = column.name();
        if (!query.nativeSql() && column.relation().mapping() == null) {
            DbSchema visible = schema.visibleFrom(query.file());
            if (visible.findDeclaredTable(table).isEmpty() && visible.findDeclaredTable(table + "s").isPresent()) {
                table += "s";
            }
            name = EntityMapping.snakeCase(name);
        }
        return indexes.visibleFrom(query.file()).covers(table, name, function, facts);
    }
}
