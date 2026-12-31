package ru.akvine.zond.rules.performance;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.performance.IndexRelations.Relation;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.QuerySpan;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Один раз разбирает запросы модуля для проверок WHERE, LIKE и недостающих индексов. */
public final class IndexAccess {
    public enum Kind { MISSING, DERIVED, EXPRESSION, WILDCARD }

    public record Issue(Path file, int line, Kind kind, String detail, boolean alternative) {
    }

    public record Index(List<Issue> issues) {
    }

    public record Key(Path file, int line, Kind kind, String detail) {
    }

    private IndexAccess() {
    }

    public static List<Issue> of(ScanContext context, Kind kind) {
        Index results = context.indexes().module(Index.class, () -> build(context));
        return results.issues().stream().filter(issue -> issue.kind() == kind).toList();
    }

    public static Index build(ScanContext context) {
        Set<QueryTexts.Location> executed = new HashSet<>();
        for (SqlSources.Query sql : SqlSources.of(context)) {
            executed.add(new QueryTexts.Location(sql.file(), sql.line(), sql.text()));
        }
        QueryIndexLookup lookup = new QueryIndexLookup(context);
        Map<Key, Issue> results = new LinkedHashMap<>();
        for (QueryTexts.QueryText query : QueryTexts.of(context)) {
            boolean used = executed.contains(new QueryTexts.Location(query.file(), query.line(), query.text()));
            for (Issue issue : inspect(query, lookup, used)) {
                Key key = new Key(issue.file(), issue.line(), issue.kind(), issue.detail());
                results.putIfAbsent(key, issue);
            }
        }
        List<Issue> issues = new java.util.ArrayList<>(DerivedAccess.collect(context));
        issues.addAll(results.values());
        return new Index(List.copyOf(issues));
    }

    public static Set<Issue> inspect(QueryTexts.QueryText query, QueryIndexLookup lookup, boolean executed) {
        SqlTokens sql = SqlTokens.parse(query.text());
        if (!sql.singleStatement() || sql.size() > 24_576 || sql.find(0, 0, "where") < 0 && sql.find(0, 0, "on") < 0) {
            return Set.of();
        }
        IndexRelations relations = lookup.relations(query, sql);
        if (!relations.bind()) {
            return Set.of();
        }
        Set<Issue> results = new LinkedHashSet<>();
        List<List<QuerySpan>> paths = relations.paths();
        for (List<QuerySpan> path : paths) {
            Map<Relation, IndexCoverage> scopes = new LinkedHashMap<>();
            for (QuerySpan predicate : path) {
                for (IndexTerm term : IndexTerm.parse(query, relations, sql, predicate)) {
                    scopes.computeIfAbsent(term.column().relation(), IndexCoverage::new).add(term);
                }
            }
            for (IndexTerm term : relations.joins()) {
                scopes.computeIfAbsent(term.column().relation(), IndexCoverage::new).add(term);
            }
            Set<Relation> reached = new HashSet<>();
            boolean changed;
            do {
                changed = false;
                for (IndexCoverage coverage : scopes.values()) {
                    changed |= coverage.resolve(query, lookup, reached);
                }
            } while (changed && reached.size() < scopes.size());
            for (IndexCoverage coverage : scopes.values()) {
                coverage.report(query, executed, paths.size() > 1, reached, results);
            }
        }
        return results;
    }

    public static String safe(String value) {
        return value.length() <= 140 && value.chars().allMatch(c -> c == '_' || c == '.' || Character.isLetterOrDigit(c))
                ? value : "";
    }
}
