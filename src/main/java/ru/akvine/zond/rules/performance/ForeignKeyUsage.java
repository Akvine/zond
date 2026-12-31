package ru.akvine.zond.rules.performance;

import ru.akvine.zond.rules.performance.EntityColumns.Mapping;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Подтверждает наличие фильтра по внешнему ключу в SQL или JPQL. Не предсказывает план выполнения. */
public final class ForeignKeyUsage {
    private static final Set<String> CLAUSES = Set.of("where", "join", "on", "order", "group", "set", "having",
            "left", "right", "inner", "outer", "full", "cross", "limit", "returning", "union", "offset");
    private static final Set<String> PREDICATES = Set.of("where", "on", "join");
    private final Map<String, Site> sites = new HashMap<>();
    private final DbSchema schema;
    private final EntityColumns entities;
    private final Set<String> candidates;

    public record Site(String location, boolean otherIndex) {
        public Site preferred(Site candidate) {
            return otherIndex && !candidate.otherIndex ? candidate : this;
        }
    }

    public ForeignKeyUsage(ScanContext context, Set<String> candidates) {
        this.candidates = candidates;
        schema = DbSchema.of(context);
        entities = new EntityColumns(ProjectClasses.of(context.sources()));
        for (QueryTexts.QueryText query : QueryTexts.of(context)) {
            inspect(query);
        }
    }

    public Optional<Site> find(String table, String column) {
        return Optional.ofNullable(sites.get(table + "." + column));
    }

    public void inspect(QueryTexts.QueryText query) {
        SqlTokens sql = SqlTokens.parse(query.text());
        if (!sql.singleStatement()) {
            return;
        }
        int command = sql.command();
        int from = sql.is(command, "update") ? command : sql.find(command, 0, "from");
        if (from < 0 || !sql.identifier(from + 1)) {
            return;
        }
        int end = sql.qualifiedNameEnd(from + 1);
        String target = query.text().substring(sql.tokens().get(from + 1).start(), sql.tokens().get(end).end());
        Mapping mapping = entities.resolve(target)
                .orElseGet(() -> new Mapping(sql.name(end), Map.of()));
        int after = sql.is(end + 1, "as") ? end + 2 : end + 1;
        String alias = sql.identifier(after) && !CLAUSES.contains(sql.symbol(after)) ? sql.name(after) : sql.name(end);
        boolean single = sql.find(after, 0, "join") < 0 && sql.find(after, 0, ",") < 0;
        Set<String> columns = new HashSet<>();
        boolean predicate = false;
        int nested = Integer.MAX_VALUE;
        for (int i = after; i < sql.size(); i++) {
            if (sql.depth(i) < nested) {
                nested = Integer.MAX_VALUE;
            }
            if (sql.depth(i) > 0 && sql.is(i, "select")) {
                nested = Math.min(nested, sql.depth(i));
            }
            if (sql.depth(i) >= nested) {
                continue;
            }
            if (sql.depth(i) == 0 && CLAUSES.contains(sql.symbol(i))) {
                predicate = PREDICATES.contains(sql.symbol(i));
                continue;
            }
            if (!predicate || !sql.identifier(i) || sql.is(i - 1, ":") || sql.is(i + 1, "(")) {
                continue;
            }
            int field = i;
            if (sql.is(i + 1, ".")) {
                if (!sql.name(i).equals(alias) || !sql.identifier(i + 2) || sql.is(i - 1, ".")) {
                    continue;
                }
                field = i + 2;
            } else if (!single || sql.is(i - 1, ".")) {
                continue;
            }
            SqlTokens.Token token = sql.tokens().get(field);
            String property = query.text().substring(token.start(), token.end());
            String column = mapping.fields().get(property);
            if (column == null && sql.is(field + 1, ".") && sql.identifier(field + 2)) {
                SqlTokens.Token component = sql.tokens().get(field + 2);
                String subfield = query.text().substring(component.start(), component.end());
                column = mapping.fields().get(property + "." + subfield);
            }
            if (column != null || mapping.fields().isEmpty()) {
                columns.add(column == null ? sql.name(field) : column);
            }
        }
        recordUsage(query, mapping.table(), columns);
    }

    public void recordUsage(QueryTexts.QueryText query, String table, Set<String> columns) {
        Site site = null;
        for (String column : columns) {
            String key = table + "." + column;
            if (!candidates.contains(key)) {
                continue;
            }
            if (site == null) {
                boolean otherIndex = schema.findDeclaredTable(table).map(found -> found.hasIndexOn(columns)).orElse(false);
                site = new Site(query.file().getFileName() + ":" + query.line(), otherIndex);
            }
            sites.merge(key, site, Site::preferred);
        }
    }
}
