package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.JdbcBatchEnvironment;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.QueryAnalysis;
import ru.akvine.zond.rules.support.QueryRead;
import ru.akvine.zond.rules.support.QueryTargets;
import ru.akvine.zond.rules.support.QueryUse;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.QueryWindow;
import ru.akvine.zond.rules.support.SelectionVolume;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.SelectDocument;

import java.util.ArrayList;
import java.util.List;

/** Правила о работе со строками используют один и тот же список загрузок с учётом видимой схемы БД. */
public abstract class SelectionRule extends AbstractRule implements ContextRule {
    public record Batch(SourceFile source, List<QueryAnalysis.Selection> selections) {
    }

    public record Index(List<Batch> batches) {
    }

    @Override
    public final List<Violation> checkContext(ScanContext context) {
        Index index = context.indexes().module(Index.class, () -> index(context));
        List<Violation> findings = new ArrayList<>();
        for (Batch batch : index.batches()) {
            findings.addAll(inspect(batch.source(), batch.selections()));
        }
        return findings;
    }

    @Override
    public final List<Violation> check(SourceFile source) {
        return inspect(source, QueryAnalysis.of(source).selections());
    }

    public abstract List<Violation> inspect(SourceFile source, List<QueryAnalysis.Selection> selections);

    public static Index index(ScanContext context) {
        List<Batch> batches = new ArrayList<>();
        for (SourceFile source : context.sources()) {
            List<QueryAnalysis.Selection> entries = QueryAnalysis.of(source).selections();
            if (entries.isEmpty()) {
                continue;
            }
            List<QueryAnalysis.Selection> candidates = entries.stream()
                    .filter(selection -> selection.use().kind() != QueryUse.Kind.OTHER
                            || selection.all() && !selection.findAll() && selection.read().terminal() == null)
                    .filter(selection -> !selection.read().zeroJdbcLimit()
                            || !JdbcBatchEnvironment.of(context).zeroLimitsRows(source.path()))
                    .filter(selection -> !small(context, selection)).toList();
            if (!candidates.isEmpty()) {
                batches.add(new Batch(source, candidates));
            }
        }
        return new Index(List.copyOf(batches));
    }

    public static boolean small(ScanContext context, QueryAnalysis.Selection entry) {
        if (entry.all() || context.textFiles().isEmpty()) {
            return false;
        }
        DbSchema schema = DbSchema.of(context).visibleFrom(entry.call());
        if (schema.isEmpty()) {
            return false;
        }
        List<String> sql = nativeStatements(entry.read());
        return !sql.isEmpty() && sql.stream().allMatch(query -> SelectDocument.smallResult(query, schema)
                || sql.size() > 1 && SelectionVolume.sql(SqlTokens.parse(query)) == QueryWindow.RESTRICTED);
    }

    public static List<String> nativeStatements(QueryRead read) {
        MethodCallExpr call = read.terminal() == null ? read.query() : read.terminal();
        if (read.terminal() == null && read.source() == QueryRead.Source.DATABASE) {
            MethodDeclaration method = QueryTargets.method(call, call.getScope().map(QueryRead::owner).orElse(null));
            return method == null ? List.of() : Queries.find(method).filter(Queries::isNative)
                    .flatMap(Queries::text).stream().toList();
        }
        if (read.terminal() == null && read.source() != QueryRead.Source.DIRECT) {
            return List.of();
        }
        if (DaoApi.templateMethod(call.getNameAsString()) && !call.getArguments().isEmpty()) {
            return QueryVariants.resolve(call.getArgument(0));
        }
        LocalDefinitions definitions = new LocalDefinitions(call);
        for (int step = 0; step < 24; step++) {
            Expression receiver = call.getScope().map(definitions::source).orElse(null);
            if (!(receiver instanceof MethodCallExpr previous)) {
                break;
            }
            if (!previous.getArguments().isEmpty() && (previous.getNameAsString().equals("sql")
                    || previous.getNameAsString().equals("createNativeQuery")
                    || previous.getNameAsString().equals("createSQLQuery"))) {
                return QueryVariants.resolve(previous.getArgument(0));
            }
            call = previous;
        }
        return List.of();
    }
}
