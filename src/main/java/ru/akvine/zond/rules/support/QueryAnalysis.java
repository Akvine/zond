package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.SourceIndexes;
import ru.akvine.zond.models.Violation;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Разбор способа загрузки и дальнейшего использования выполняется один раз для всех правил. */
public record QueryAnalysis(List<Selection> selections) {
    private static final SourceIndexes.Key<QueryAnalysis> KEY = new SourceIndexes.Key<>();

    public static QueryAnalysis of(SourceFile source) {
        return source.indexed(KEY, QueryAnalysis::inspect);
    }

    public static QueryAnalysis inspect(SourceFile source) {
        List<Selection> results = new ArrayList<>();
        DaoSelections direct = new DaoSelections(source);
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            QueryRead read = direct.inspect(call);
            if (read == null) {
                read = QueryRead.inspect(call);
            }
            if (read != null && !TestClasses.isFixture(source, call)) {
                results.add(new Selection(read, QueryUse.from(read)));
            }
        }
        return new QueryAnalysis(List.copyOf(results));
    }

    public Selection collectedBy(MethodCallExpr terminal) {
        for (Selection selection : selections) {
            if (selection.use().buffer() == terminal && selection.findAll()) {
                return selection;
            }
        }
        return null;
    }

    public record Selection(QueryRead read, QueryUse use) {
        public MethodCallExpr call() {
            return read.query();
        }

        public boolean all() {
            return read.window() == QueryWindow.ALL;
        }

        public boolean findAll() {
            return all() && read.source() != QueryRead.Source.DIRECT && call().getNameAsString().equals("findAll");
        }

        public String rows() {
            if (read.window() == QueryWindow.POSSIBLE) {
                return "потенциально большую выборку";
            }
            return all() ? "всю выборку" : "все подходящие строки";
        }

        public Violation describe(Violation finding, Node site, boolean explain) {
            MethodCallExpr source = call();
            FindingEvidence.Origin origin = FindingEvidence.Origin.at(finding.file(), source.getName());
            FindingEvidence.Origin delegated = originOfDelegate(finding.file());
            FindingEvidence evidence = delegated == null
                    ? FindingEvidence.at(site, FindingEvidence.Kind.RULE, List.of(origin))
                    : FindingEvidence.at(site, FindingEvidence.Kind.CALL_CHAIN, List.of(origin, delegated));
            Violation risk = finding.withEvidence(evidence);
            if (read.window() == QueryWindow.POSSIBLE) {
                risk = risk.withConfidence(Confidence.SUSPICION);
            }
            if (!explain || !origin.precise() || use.site() == null && delegated == null) {
                return risk;
            }
            List<Violation.Step> path = new ArrayList<>();
            if (delegated != null) {
                path.add(new Violation.Step(delegated.file(), delegated.line(),
                        "материализация через " + read.terminal().getNameAsString(), 0));
            }
            path.add(new Violation.Step(finding.file(), origin.line(), "загрузка через " + source.getNameAsString(), 0));
            if (use.site() != null) {
                int line = use.site().getName().getBegin().map(position -> position.line).orElse(finding.line());
                path.add(new Violation.Step(finding.file(), line, "обработка в памяти через " + use.site().getNameAsString(), 0));
            }
            return risk.withSteps(path);
        }

        public FindingEvidence.Origin originOfDelegate(Path file) {
            if (read.terminal() == null) {
                return null;
            }
            Path location = read.terminal().findCompilationUnit().orElse(null) == call().findCompilationUnit().orElse(null)
                    ? file : Modules.fileOf(read.terminal()).orElse(null);
            if (location == null) {
                return null;
            }
            FindingEvidence.Origin origin = FindingEvidence.Origin.at(location, read.terminal().getName());
            return origin.precise() ? origin : null;
        }
    }
}
