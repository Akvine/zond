package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Общие результаты для двух уровней риска. Один участок кода получает наиболее конкретную диагностику. */
public record OffsetAnalysis(List<Occurrence> occurrences) {
    private static final PerSources<OffsetAnalysis> CACHE = new PerSources<>();

    public record Occurrence(SourceFile file, Node site, String label, OffsetProgress.Evidence evidence) {
        public boolean deep() {
            return evidence != null;
        }
    }

    public static OffsetAnalysis of(List<SourceFile> sources) {
        return CACHE.get(sources, OffsetAnalysis::analyze);
    }

    public static OffsetAnalysis analyze(List<SourceFile> sources) {
        OffsetProgress progress = new OffsetProgress(sources);
        List<Occurrence> results = new ArrayList<>();
        for (SourceFile source : sources) {
            Map<Integer, Occurrence> lines = new TreeMap<>();
            for (Parameter parameter : source.nodesOf(Parameter.class)) {
                if (PageOffset.handler(parameter) && !TestClasses.isInside(parameter)) {
                    String label = "параметр '" + parameter.getNameAsString() + "' обработчика запроса";
                    lines.put(line(parameter), new Occurrence(source, parameter, label, null));
                }
            }
            JpaQueryWindows jpa = new JpaQueryWindows(source);
            PageDemand demand = new PageDemand();
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (call.getNameAsString().equals("setFirstResult") && call.getArguments().size() == 1
                        && call.getScope().isPresent() && PageOffset.jpa(call)) {
                    jpa.add(call);
                    continue;
                }
                PageOffset offset = PageOffset.of(call);
                if (offset != null && demand.used(call, 0)) {
                    add(lines, source, offset, progress);
                }
            }
            for (PageOffset offset : jpa.reads(source)) {
                add(lines, source, offset, progress);
            }
            for (ObjectCreationExpr creation : source.nodesOf(ObjectCreationExpr.class)) {
                add(lines, source, PageOffset.of(creation), progress);
            }
            for (PageOffset query : OffsetQueries.find(source)) {
                add(lines, source, query, progress);
            }
            results.addAll(lines.values());
        }
        return new OffsetAnalysis(List.copyOf(results));
    }

    public static void add(Map<Integer, Occurrence> lines, SourceFile source, PageOffset offset, OffsetProgress progress) {
        if (offset == null) {
            return;
        }
        Expression site = offset.site();
        if (!RepeatedExecutions.active(site) || TestClasses.isFixture(source, site)) {
            return;
        }
        OffsetProgress.Evidence evidence = progress.evidence(offset);
        if (evidence == null && (offset.next() || Loops.isRepeated(site)
                || offset.value() != null && ValueOrigins.number(offset.value()) == 0)) {
            return;
        }
        Occurrence finding = new Occurrence(source, site, offset.label(), evidence);
        lines.merge(line(site), finding, (first, second) -> first.deep() ? first : second);
    }

    public static int line(Node node) {
        return node.getBegin().map(position -> position.line).orElse(0);
    }
}
