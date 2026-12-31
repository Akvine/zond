package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.KeyLookups;
import ru.akvine.zond.rules.support.LookupCallers;
import ru.akvine.zond.rules.support.LookupRepeat;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RecursiveLookup;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

@Component
public class LinearSearchInsteadOfMapRule extends RepeatedSearchRule {
    private static final RuleParameter MAX_CALL_DEPTH = new RuleParameter(
            "max-call-depth", 3, "Сколько вызовов от цикла до поиска учитывать. 0 отключает переходы между методами");
    private static final String EXISTING_MAP =
            "Если ключи сравниваются тем же способом, используйте get или containsKey у исходной Map";

    public record IndexKey(String source, List<String> properties) {
        public static IndexKey of(String source, KeyLookups.Lookup lookup) {
            // Локальные имена в разных filter (row.id и item.id) не меняют нужный индекс.
            List<String> properties = lookup.properties();
            List<String> selectors = new ArrayList<>();
            for (int i = 0; i < properties.size(); i++) {
                String property = properties.get(i);
                KeyLookups.KeyMatch match = lookup.matches().get(i);
                String path = match.whole() ? "" : property.substring(property.indexOf('.') + 1);
                selectors.add(match.equality() + "/" + path);
            }
            return new IndexKey(source, List.copyOf(selectors));
        }
    }

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MAX_CALL_DEPTH);
    }

    @Override
    public String code() {
        return RuleCodes.LINEAR_SEARCH_INSTEAD_OF_MAP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет линейный поиск по ключу, когда можно использовать существующую Map или один раз построить индекс";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Violation> violations = new ArrayList<>();
        List<LookupCallers.Summary> summaries = new ArrayList<>();
        Set<Node> mapSearches = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MapIterationScan.Visit visit : MapIterationScan.analyze(sourceFiles, targetJava())) {
            if (visit.search() == null) {
                continue;
            }
            mapSearches.add(visit.search().place());
            if (!visit.readsValue() && !TestClasses.isInside(visit.site())) {
                violations.add(violation(visit.source(), visit.site(), visit.search().advice()));
            }
        }
        for (SourceFile source : sourceFiles) {
            lookups(source).filter(lookup -> !mapSearches.contains(lookup.place())).forEach(lookup -> {
                if (KeyLookups.isRepeated(lookup, targetJava())) {
                    violations.add(violation(source, lookup.place(),
                            "Поиск в " + where(lookup) + " повторяется в цикле. " + advice(lookup, true)));
                    return;
                }
                RecursiveLookup.find(lookup).ifPresentOrElse(recursive -> {
                    FindingEvidence.Origin origin = new FindingEvidence.Origin(source.path(),
                            recursive.getBegin().map(position -> position.line).orElse(0));
                    String key = lookup.matches().size() > 1 ? "составных ключей" : "ключей";
                    violations.add(violation(source, lookup.place(), "Метод '" + recursive.getNameAsString()
                            + "' рекурсивно пополняет список и повторяет поиск в " + where(lookup)
                            + ". Если на каждом шаге приходится обходить накопленные элементы, возможно O(N²) сравнений."
                            + " Передавайте вместе со списком Set посещённых " + key + " или Map для получения элемента")
                            .withEvidence(FindingEvidence.at(lookup.place(), FindingEvidence.Kind.CALL_CHAIN, List.of(origin))));
                }, () -> LookupCallers.summarize(lookup).ifPresent(summaries::add));
            });
        }
        if (!summaries.isEmpty()) {
            checkCallers(sourceFiles, summaries, violations);
        }
        violations.sort(Comparator.comparing(Violation::file).thenComparingInt(Violation::line));
        return violations;
    }

    private Stream<KeyLookups.Lookup> lookups(SourceFile source) {
        return Stream.of(source.nodesOf(MethodCallExpr.class).stream().map(KeyLookups::ofOperation),
                        source.nodesOf(WhileStmt.class).stream().map(KeyLookups::ofLoop),
                        source.nodesOf(ForEachStmt.class).stream().map(KeyLookups::ofLoop),
                        source.nodesOf(ForStmt.class).stream().map(KeyLookups::ofLoop))
                .flatMap(stream -> stream)
                .flatMap(Optional::stream)
                .filter(lookup -> LookupRepeat.active(lookup.place()));
    }

    private void checkCallers(List<SourceFile> sources, List<LookupCallers.Summary> summaries, List<Violation> violations) {
        int depth = value(MAX_CALL_DEPTH);
        Map<CompilationUnit, SourceFile> files = new IdentityHashMap<>();
        sources.forEach(file -> files.put(file.unit(), file));
        Map<MethodCallExpr, Map<IndexKey, Integer>> reported = new IdentityHashMap<>();
        Optional<CallGraph.Invocations> graph = depth > 0 ? Optional.of(CallGraph.invocations(sources)) : Optional.empty();
        for (LookupCallers.Summary summary : summaries) {
            KeyLookups.Lookup lookup = summary.lookup();
            List<LookupCallers.Repetition> calls = graph.map(index -> LookupCallers.find(index, summary, depth, targetJava()))
                    .orElseGet(List::of);
            for (LookupCallers.Repetition call : calls) {
                MethodCallExpr site = call.site();
                List<FindingEvidence.Origin> origins = new ArrayList<>();
                call.path().forEach(step -> origins.add(origin(files, step)));
                origins.add(origin(files, lookup.place()));
                Integer previous = reported.computeIfAbsent(site, ignored -> new HashMap<>())
                        .putIfAbsent(IndexKey.of(call.source(), lookup), violations.size());
                if (previous != null) {
                    mergeOrigins(violations, previous, site, origins);
                    continue;
                }
                String message = "Вызов '" + site.getNameAsString() + "' в цикле может повторять поиск в '"
                        + call.source() + "' по '" + String.join(", ", lookup.properties()) + "'"
                        + " внутри метода '" + summary.method().getNameAsString() + "'. " + advice(lookup, false);
                Violation finding = violation(files.get(site.findCompilationUnit().orElseThrow()), site, message)
                        .withEvidence(FindingEvidence.at(site, FindingEvidence.Kind.CALL_CHAIN, origins));
                violations.add(call.freshOwner() ? finding.withConfidence(Confidence.SUSPICION) : finding);
            }
            // Обнаружив конкретный вызов в цикле, не дублируем его подозрением в определении метода.
            if (calls.isEmpty() && summary.inputs().usesField() && lookup.findsOne()) {
                String suggestion = searchesMapKey(lookup) ? EXISTING_MAP
                        : "Если коллекция велика или метод вызывается часто, храните рядом Map по этому ключу"
                                + " и обновляйте её при изменении данных";
                violations.add(violation(files.get(lookup.place().findCompilationUnit().orElseThrow()), lookup.place(),
                        "Метод ищет элемент в " + where(lookup) + " перебором. " + suggestion)
                        .withConfidence(Confidence.SUSPICION));
            }
        }
    }

    private void mergeOrigins(List<Violation> violations, int index, MethodCallExpr site, List<FindingEvidence.Origin> origins) {
        Violation previous = violations.get(index);
        LinkedHashSet<FindingEvidence.Origin> all = new LinkedHashSet<>(previous.evidence().origins());
        all.addAll(origins);
        violations.set(index, previous.withEvidence(FindingEvidence.at(site, FindingEvidence.Kind.CALL_CHAIN, List.copyOf(all))));
    }

    private FindingEvidence.Origin origin(Map<CompilationUnit, SourceFile> files, Node node) {
        SourceFile source = files.get(node.findCompilationUnit().orElseThrow());
        return new FindingEvidence.Origin(source.path(), node.getBegin().map(position -> position.line).orElse(0));
    }

    private String where(KeyLookups.Lookup lookup) {
        return "'" + Nodes.receiverLabel(lookup.collection()) + "' по '" + String.join(", ", lookup.properties()) + "'";
    }

    private String advice(KeyLookups.Lookup lookup, boolean direct) {
        String cost = "В худшем случае выполняется O(N×M) сравнений. ";
        if (lookup.uses(KeyLookups.Equality.IGNORE_CASE)) {
            return cost + "Для строк подойдёт TreeMap с String.CASE_INSENSITIVE_ORDER."
                    + " Сохраните остальные ограничения, порядок и все совпадения.";
        }
        if (lookup.uses(KeyLookups.Equality.ORDER)) {
            return cost + "Подготовьте TreeMap с тем же порядком сравнения. Равенство по compareTo может"
                    + " отличаться от equals. Сохраните дубликаты и проверьте оставшиеся условия.";
        }
        if (searchesMapKey(lookup)) {
            return cost + EXISTING_MAP;
        }
        if (lookup.whole()) {
            return cost + "Если важен только факт совпадения по equals, подготовьте Set перед циклом."
                    + " Для получения самих элементов сохраните в Map все совпадения в исходном порядке.";
        }
        String key = lookup.matches().size() > 1 ? " по составному ключу"
                : direct ? " и используйте get(" + Nodes.receiverLabel(lookup.matches().getFirst().key()) + ")" : " по этому ключу";
        return cost + "Для неизменных данных соберите перед циклом Map" + key
                + ". Сохраните способ сравнения ключей и порядок совпадений. Для нескольких значений подойдёт groupingBy";
    }

    private boolean searchesMapKey(KeyLookups.Lookup lookup) {
        return lookup.collection() instanceof MethodCallExpr view && view.getNameAsString().equals("entrySet")
                && lookup.matches().getFirst().property() instanceof MethodCallExpr property
                && property.getNameAsString().equals("getKey") && property.getScope().filter(Expression::isNameExpr).isPresent();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
