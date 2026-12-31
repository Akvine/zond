package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.JpqlPaths;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.PredicatePaths;
import ru.akvine.zond.rules.support.sql.QuerySpan;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Одна область видимости SELECT, UPDATE или DELETE. Алиасы разных соединений одной таблицы независимы. */
public final class IndexRelations {
    private static final Set<String> END = Set.of("order", "group", "having", "limit", "offset", "fetch",
            "returning", "for", "window", "qualify", ";");
    private static final Set<String> RESERVED = Set.of("left", "outer", "inner", "right", "full", "cross",
            "join", "on", "using", "set", "where", "order", "group", "limit", "offset", "fetch", "returning", "for");
    private static final Set<String> UNSUPPORTED = Set.of("union", "intersect", "except", "minus", "lateral",
            "right", "full", "natural", "cross", "using");
    private final Map<String, Relation> aliases = new LinkedHashMap<>();
    private final List<QuerySpan> predicates = new ArrayList<>();
    private final Map<String, Relation> implicit = new LinkedHashMap<>();
    private final List<IndexTerm> joins = new ArrayList<>();
    private final QueryTexts.QueryText query;
    private final SqlTokens sql;
    private final DbSchema schema;
    private final EntityColumns entities;
    private final JpqlPaths.Scope scope;

    public record Relation(String alias, String owner, DbSchema.Table table, EntityColumns.Mapping mapping,
                           boolean optional) {
        public Column field(String property) {
            String name = mapping == null ? DbSchema.name(property) : mapping.column(property);
            if (name == null || mapping == null && property.indexOf('.') >= 0) {
                return null;
            }
            return physical(name);
        }

        public Column physical(String name) {
            if (name == null || name.isEmpty()) {
                return null;
            }
            DbSchema.Column column = table == null ? null : table.findDeclaredColumn(name).orElse(null);
            return new Column(this, name, column);
        }
    }

    public record Column(Relation relation, String name, DbSchema.Column declaration) {
        public String reference() {
            return relation.owner() + "." + name;
        }

        public boolean searchable() {
            return declaration != null && !declaration.type().equals("boolean") && !declaration.type().equals("bool")
                    && (relation.mapping() == null || !relation.mapping().flag(name));
        }
    }

    public IndexRelations(QueryTexts.QueryText query, SqlTokens sql, DbSchema schema, EntityColumns entities,
                          JpqlPaths paths) {
        this.query = query;
        this.sql = sql;
        this.schema = schema;
        this.entities = entities;
        List<JpqlPaths.Scope> scopes = query.nativeSql() || paths == null ? List.of()
                : JpqlPaths.Scope.split(SqlLexer.mask(query.text()));
        scope = scopes.size() == 1 ? scopes.getFirst() : null;
        if (scope != null) {
            scope.bindAliases(paths);
        }
    }

    public boolean bind() {
        int command = sql.command();
        boolean update = sql.is(command, "update");
        int root = update ? command : sql.find(command, 0, "from");
        if (root < 0 || !sql.singleStatement() || sql.is(0, "with") || sql.is(command, "insert")
                || sql.size() > 24_576 || !add(root + 1, false)) {
            return false;
        }
        int begin = -1;
        int end = sql.size();
        for (int i = root + 1; i < sql.size(); i++) {
            if (sql.depth(i) != 0 || sql.is(i - 1, ".")) {
                continue;
            }
            String word = sql.symbol(i);
            if (UNSUPPORTED.contains(word) || update && word.equals("from") || word.equals(",") && !update) {
                return false;
            }
            if (word.equals("join")) {
                if (begin >= 0) {
                    int boundary = sql.is(i - 1, "outer") ? i - 2 : i;
                    if (sql.is(boundary - 1, "left") || sql.is(boundary - 1, "inner")) {
                        boundary--;
                    }
                    predicates.add(new QuerySpan(begin, boundary));
                    begin = -1;
                }
                boolean optional = sql.is(i - 1, "left") || sql.is(i - 1, "outer") && sql.is(i - 2, "left");
                if (!add(sql.is(i + 1, "fetch") ? i + 2 : i + 1, optional)) {
                    return false;
                }
            } else if (word.equals("where") || word.equals("on")) {
                if (begin >= 0) {
                    predicates.add(new QuerySpan(begin, i));
                }
                begin = i + 1;
            } else if (END.contains(word) && !sql.is(i - 1, "join") && !sql.is(i + 1, "(")) {
                end = i;
                break;
            }
        }
        if (begin >= 0) {
            predicates.add(new QuerySpan(begin, end));
        }
        return !predicates.isEmpty();
    }

    public boolean add(int first, boolean optional) {
        if (aliases.size() >= 12 || !sql.identifier(first)) {
            return false;
        }
        int last = sql.qualifiedNameEnd(first);
        if (sql.is(last + 1, "(")) {
            return false;
        }
        int next = sql.is(last + 1, "as") ? last + 2 : last + 1;
        int alias = sql.identifier(next) && !RESERVED.contains(sql.symbol(next)) ? next : last;
        String name = sql.name(alias);
        String owner = sql.name(last);
        EntityColumns.Mapping mapping = null;
        if (!query.nativeSql() && entities != null) {
            Optional<ClassOrInterfaceDeclaration> entity = scope == null ? Optional.empty() : scope.alias(raw(alias));
            mapping = entity.map(entities::map).orElseGet(() -> entities.resolve(
                    query.text().substring(sql.tokens().get(first).start(), sql.tokens().get(last).end())).orElse(null));
            if (mapping != null) {
                owner = mapping.table();
            }
        }
        DbSchema.Table table = schema == null || !query.nativeSql() && mapping == null ? null
                : schema.findDeclaredTable(owner).filter(found -> !found.isOpaque()).orElse(null);
        String qualified = first != last && query.nativeSql() ? sql.name(first) + "." + owner : owner;
        Relation relation = new Relation(name, qualified, table, mapping, optional);
        if (!query.nativeSql() && mapping != null && last > first) {
            Relation parent = aliases.get(sql.name(first));
            for (int i = first + 2; i < last && parent != null; i += 2) {
                parent = navigate(parent, raw(i));
            }
            if (parent != null && parent.mapping() != null) {
                connect(parent, raw(last), relation);
            }
        }
        return aliases.putIfAbsent(name, relation) == null;
    }

    public String raw(int token) {
        SqlTokens.Token value = sql.tokens().get(token);
        return value.quoted() ? sql.name(token) : query.text().substring(value.start(), value.end());
    }

    public Column column(QuerySpan expression) {
        QuerySpan value = PredicatePaths.unwrap(sql, expression);
        int start = value.start();
        if (value.empty() || !sql.identifier(start) || sql.qualifiedNameEnd(start) != value.end() - 1) {
            return null;
        }
        if (value.size() == 1) {
            if (aliases.size() == 1) {
                return aliases.values().iterator().next().field(raw(start));
            }
            Column result = null;
            for (Relation relation : aliases.values()) {
                Column field = relation.field(raw(start));
                if (relation.table() == null) {
                    return null;
                }
                if (field != null && field.declaration() != null) {
                    if (result != null) {
                        return null;
                    }
                    result = field;
                }
            }
            return result;
        }
        Relation owner = aliases.get(sql.name(start));
        if (owner == null || value.size() > 19) {
            return null;
        }
        for (int i = start + 2; i + 1 < value.end(); i += 2) {
            if (i + 3 == value.end()) {
                Column direct = owner.field(raw(i) + "." + raw(i + 2));
                if (direct != null) {
                    return direct;
                }
            }
            owner = navigate(owner, raw(i));
            if (owner == null) {
                return null;
            }
        }
        return owner.field(raw(value.end() - 1));
    }

    /** Путь вида order.account.region способен добавить неявное соединение даже без JOIN в тексте. */
    public Relation navigate(Relation owner, String field) {
        if (owner.mapping() == null) {
            return null;
        }
        String key = owner.alias() + "." + field;
        Relation previous = implicit.get(key);
        if (previous != null) {
            return previous;
        }
        EntityColumns.Link link = owner.mapping().link(field);
        if (link == null || implicit.size() >= 16) {
            return null;
        }
        EntityColumns.Mapping target = entities.map(link.target());
        DbSchema.Table table = schema.findDeclaredTable(target.table()).filter(t -> !t.isOpaque()).orElse(null);
        Relation relation = new Relation(key, target.table(), table, target, false);
        implicit.put(key, relation);
        connect(owner, field, relation);
        return relation;
    }

    /** Обратная сторона mappedBy ссылается на тот же внешний ключ в дочерней таблице. */
    public void connect(Relation owner, String property, Relation target) {
        EntityColumns.Link link = owner.mapping().link(property);
        if (link == null || target.mapping() == null) {
            return;
        }
        Relation child = owner;
        Relation parent = target;
        String field = property;
        if (!link.mappedBy().isEmpty()) {
            field = link.mappedBy();
            child = target;
            parent = owner;
            link = child.mapping().link(field);
        }
        if (link == null || !link.mappedBy().isEmpty()) {
            return;
        }
        Column foreign = child.field(field);
        String name = link.referenced().isEmpty() ? parent.mapping().identifier() : link.referenced();
        Column key = parent.physical(name);
        if (foreign != null && key != null && foreign.declaration() != null && key.declaration() != null) {
            joins.add(IndexTerm.join(foreign, key));
            joins.add(IndexTerm.join(key, foreign));
        }
    }

    public List<List<QuerySpan>> paths() {
        List<List<QuerySpan>> result = List.of(List.of());
        PredicatePaths parser = new PredicatePaths(sql);
        for (QuerySpan predicate : predicates) {
            result = PredicatePaths.combine(result, parser.alternatives(predicate));
            if (result.isEmpty()) {
                return List.of();
            }
        }
        return result;
    }

    public List<IndexTerm> joins() {
        return List.copyOf(joins);
    }
}
