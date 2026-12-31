package ru.akvine.zond.rules.performance;

import ru.akvine.zond.rules.files.IndexFilter;
import ru.akvine.zond.rules.performance.IndexRelations.Column;
import ru.akvine.zond.rules.performance.IndexRelations.Relation;
import ru.akvine.zond.rules.support.QueryTexts;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Для каждого варианта WHERE определяем, возможен ли поиск по индексу.
 * Сначала известны константы и параметры. После выбора строк одной таблицы известны ключи для JOIN. */
public final class IndexCoverage {
    private final Relation relation;
    private final List<IndexTerm> terms = new ArrayList<>();
    private final Set<IndexFilter.Fact> facts = new HashSet<>();
    private boolean covered;

    public IndexCoverage(Relation relation) {
        this.relation = relation;
    }

    public void add(IndexTerm term) {
        terms.add(term);
        if (!term.operand().plain()) {
            return;
        }
        String column = term.column().name();
        if (!term.literal().isEmpty()) {
            facts.add(new IndexFilter.Fact(column, term.literal()));
        }
        if (!term.allowsNull()) {
            facts.add(new IndexFilter.Fact(column, IndexFilter.NON_NULL));
        }
    }

    public boolean resolve(QueryTexts.QueryText query, QueryIndexLookup lookup, Set<Relation> reached) {
        if (covered) {
            return false;
        }
        for (IndexTerm term : terms) {
            if (term.joined() != null && !reached.contains(term.joined().relation())) {
                continue;
            }
            if (matches(query, term, lookup)) {
                covered = true;
                reached.add(relation);
                return true;
            }
        }
        return false;
    }

    public boolean matches(QueryTexts.QueryText query, IndexTerm term, QueryIndexLookup lookup) {
        IndexOperand value = term.operand();
        if (!term.usable() && term.pattern() == null || term.pattern() != null && term.pattern().wildcard()) {
            return false;
        }
        if (value.plain()) {
            return term.usable() && relation.table() != null && term.column().declaration() != null
                    && relation.table().hasIndexOn(List.of(term.column().name()), facts);
        }
        return value.expressionIndex() && lookup.expressionIndex(query, term.column(), value.operation(), facts);
    }

    public void report(QueryTexts.QueryText query, boolean executed, boolean alternatives, Set<Relation> reached,
                       Set<IndexAccess.Issue> output) {
        if (covered) {
            return;
        }
        boolean specialized = false;
        for (IndexTerm term : terms) {
            Column column = term.column();
            if (term.pattern() != null && term.pattern().wildcard()) {
                int line = term.pattern().binding() == null ? query.line()
                        : term.pattern().binding().getBegin().map(pos -> pos.line).orElse(query.line());
                output.add(new IndexAccess.Issue(query.file(), line, IndexAccess.Kind.WILDCARD, "", alternatives));
                specialized = true;
            } else if (term.operand().actionable() && (term.joined() == null || reached.contains(term.joined().relation()))) {
                String operation = term.operand().operation();
                String target = IndexAccess.safe(column.reference());
                String detail = operation + (target.isEmpty() ? "" : " [" + target + "]");
                output.add(new IndexAccess.Issue(query.file(), query.line(), IndexAccess.Kind.EXPRESSION, detail, alternatives));
                specialized = true;
            }
        }
        if (!executed || specialized || relation.table() == null) {
            return;
        }
        for (IndexTerm term : terms) {
            if (!term.usable() || !term.operand().plain() || !term.column().searchable()
                    || term.joined() != null && !reached.contains(term.joined().relation())) {
                continue;
            }
            String name = IndexAccess.safe(term.column().reference());
            if (!name.isEmpty()) {
                output.add(new IndexAccess.Issue(query.file(), query.line(), IndexAccess.Kind.MISSING, name, alternatives));
                return;
            }
        }
    }
}
