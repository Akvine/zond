package ru.akvine.zond.rules.files;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.JpaEntities;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.SqlColumns;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SqlTokens;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Примеры использования колонки в текущем коде. Отсутствие примера не доказывает отсутствие старых клиентов. */
public final class MigrationConsumers {
    public record Column(String table, String name) {}
    public record Use(Path file, String description) {}

    private final ScanContext context;
    private final Map<Column, List<Use>> consumers = new HashMap<>();
    private boolean indexed;

    public MigrationConsumers(ScanContext context) {
        this.context = context;
    }

    public Optional<String> find(Path migration, String table, String column) {
        if (!indexed) {
            collect();
            indexed = true;
        }
        List<Use> uses = consumers.get(new Column(table, column));
        if (uses == null) {
            return Optional.empty();
        }
        Modules modules = Modules.of(context.sources());
        return uses.stream().filter(use -> !modules.areSeparate(migration, use.file()))
                .map(Use::description).findFirst();
    }

    public String previous(Path migration, String table, String column) {
        return MigrationBaseline.of(context).find(migration, new Column(table, column), Modules.of(context.sources()))
                .map(site -> " В точке ответвления старое имя использует " + site + ".").orElse("");
    }

    public void export(Map<Column, List<Use>> result) {
        collect();
        consumers.forEach((column, sites) ->
                result.computeIfAbsent(column, ignored -> new ArrayList<>()).addAll(sites));
    }

    public void collect() {
        ProjectClasses classes = ProjectClasses.of(context.sources());
        for (SourceFile source : context.sources()) {
            if (TestPaths.isTest(source.path())) {
                continue;
            }
            for (ClassOrInterfaceDeclaration entity : JpaEntities.findEntities(source)) {
                if (Annotations.find(entity, "Table").flatMap(table -> Queries.member(table, "schema")).isPresent()) {
                    continue;
                }
                EntityMapping.tableName(entity, classes).ifPresent(table -> {
                    remember(table, "", source.path(), "сущность " + entity.getNameAsString());
                    for (EntityMapping.MappedField field : EntityMapping.fields(entity, classes)) {
                        if (field.mapping().flatMap(mapping -> EntityMapping.member(mapping, "name")).isPresent()) {
                            String property = entity.getNameAsString() + "." + field.variable().getNameAsString();
                            String lob = Annotations.has(field.field(), "Lob") ? " (@Lob)" : "";
                            remember(table, field.column(), source.path(), "поле " + property + lob);
                        }
                    }
                });
            }
        }
        for (SqlSources.Query usage : SqlSources.of(context)) {
            if (usage.nativeSql()) {
                SqlTokens tokens = SqlTokens.parse(usage.text());
                if (hasExplicitSchema(tokens)) {
                    continue;
                }
                SqlColumns fields = new SqlColumns(tokens);
                String reference = "запрос в " + usage.file().getFileName() + " на строке " + usage.line();
                fields.references().forEach((table, columns) -> {
                    remember(table, "", usage.file(), reference);
                    columns.forEach(column -> remember(table, column, usage.file(), reference));
                });
            }
        }
    }

    public boolean hasExplicitSchema(SqlTokens query) {
        for (int i = 0; i + 2 < query.size(); i++) {
            if (query.is(i + 2, ".") && (query.is(i, "from") || query.is(i, "join")
                    || query.is(i, "into") || query.is(i, "update"))) {
                return true;
            }
        }
        return false;
    }

    public void remember(String table, String column, Path file, String description) {
        Column key = new Column(table.toLowerCase(Locale.ROOT), column.toLowerCase(Locale.ROOT));
        consumers.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Use(file, description));
    }
}
