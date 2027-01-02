package ru.akvine.zond.models;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Сведения о пропусках нужны и без подробной статистики, в частности при сравнении снимков. */
public final class AnalysisCoverage {
    private static final DataKey<Path> PATH = new DataKey<>() {};
    private final Map<Path, FindingContext.Framework> frameworks = new ConcurrentHashMap<>();
    private final Map<Path, Set<Gap>> gaps = new ConcurrentHashMap<>();
    private final Map<Path, IncompleteMethod> incompleteMethods = new ConcurrentHashMap<>();
    private final Set<String> missing = ConcurrentHashMap.newKeySet();
    private final Set<String> reasons = ConcurrentHashMap.newKeySet();
    private List<String> missingModels = List.of();
    private DependencyCoverage dependencies = DependencyCoverage.EMPTY;
    private boolean unassigned;
    private List<Path> failedFiles = List.of();
    private List<JavaParseDiagnostic> diagnostics = List.of();

    public record Gap(int start, int end, int column, int endColumn, String reason) {
        public Gap(int start, int end, String reason) {
            this(start, end, 0, 0, reason);
        }

        public boolean overlaps(FindingEvidence.Origin site) {
            int stop = site.precise() ? site.endLine() : site.line();
            if (start > stop || site.line() > end) {
                return false;
            }
            if (!site.precise() || column == 0) {
                return true;
            }
            return (start != stop || column <= site.endColumn())
                    && (site.line() != end || site.column() <= endColumn);
        }
    }

    public void register(SourceFile file) {
        file.unit().setData(PATH, file.path());
        frameworks.put(file.path(), FindingContext.Framework.of(file.unit()));
    }

    public FindingContext context(Violation issue) {
        FindingContext.Framework framework = frameworks.getOrDefault(issue.file(), issue.evidence().context().framework());
        List<FindingEvidence.Origin> origins = issue.evidence().origins();
        for (int i = origins.size() - 1; i >= 0; i--) {
            FindingContext.Framework source = frameworks.get(origins.get(i).file());
            if (source != null && source != FindingContext.Framework.JAVA && source != FindingContext.Framework.JUNIT) {
                framework = source;
                break;
            }
        }
        FindingContext.Completeness status = missingInputs(issue) ? FindingContext.Completeness.MISSING_INPUTS
                : FindingContext.Completeness.COMPLETE;
        if (issue.evidence().kind() == FindingEvidence.Kind.PARTIAL || !limitations(issue).isEmpty()) {
            status = FindingContext.Completeness.LIMITED;
        }
        return new FindingContext(framework, status);
    }

    public static java.util.Optional<FindingEvidence.Origin> origin(Node node) {
        return node.findCompilationUnit().filter(unit -> unit.containsData(PATH)).flatMap(unit ->
                node.getBegin().map(position -> FindingEvidence.Origin.at(unit.getData(PATH), node)));
    }

    public void inputs(LoadResult loaded, Collection<String> unresolved) {
        failedFiles = List.copyOf(loaded.failedFiles());
        diagnostics = loaded.diagnostics();
        if (diagnostics.stream().anyMatch(JavaParseDiagnostic::recovered)) {
            for (SourceFile source : loaded.sources()) {
                IncompleteMethod fragment = IncompleteMethod.of(source.unit());
                if (fragment.present()) {
                    incompleteMethods.put(source.path(), fragment);
                }
            }
        }
        for (JavaParseDiagnostic diagnostic : diagnostics) {
            if (diagnostic.recovered()) {
                gaps.computeIfAbsent(diagnostic.file(), ignored -> ConcurrentHashMap.newKeySet())
                        .add(new Gap(diagnostic.line(), diagnostic.line(), diagnostic.message()));
            }
        }
        missing.addAll(unresolved);
        loaded.failedLibraries().forEach(path -> missing.add(path.toString()));
        unassigned = !dependencies.covers(missing);
    }

    public void libraries(ModuleClasspath classpath) {
        dependencies = new DependencyCoverage(classpath);
        classpath.modules().values().forEach(scope -> missing.addAll(scope.missing()));
        unassigned = !dependencies.covers(missing);
        missingModels = classpath.missingModels();
        if (!missingModels.isEmpty()) {
            reasons.add("Недоступны модели зависимостей · " + missingModels.size() + " ("
                    + String.join(", ", missingModels.stream().sorted().limit(5).toList()) + ")");
        }
        List<String> guessed = classpath.modules().values().stream().flatMap(scope -> scope.estimated().stream())
                .map(path -> path.getFileName().toString()).distinct().sorted().toList();
        if (!guessed.isEmpty()) {
            reasons.add("Приблизительно выбраны версии библиотек · " + guessed.size() + " ("
                    + String.join(", ", guessed.stream().limit(5).toList()) + ")");
        }
    }

    public void limit(Node site, String reason) {
        reasons.add(reason);
        site.findCompilationUnit().filter(unit -> unit.containsData(PATH)).ifPresent(unit ->
                site.getRange().ifPresent(range -> gaps.computeIfAbsent(unit.getData(PATH), ignored ->
                        ConcurrentHashMap.newKeySet()).add(new Gap(range.begin.line, range.end.line,
                        range.begin.column, range.end.column, reason))));
    }

    public void partialProfiles(List<String> profiles) {
        reasons.add("Ограничения в профилях Spring · " + String.join(" или ", profiles));
    }

    public boolean missingInputs() {
        return !missing.isEmpty() || globalGap();
    }

    public boolean globalGap() {
        return unassigned || !failedFiles.isEmpty() || !diagnostics.isEmpty() || !missingModels.isEmpty();
    }

    public boolean missingInputs(Violation issue) {
        if (globalGap()) {
            return true;
        }
        if (missing.isEmpty()) {
            return false;
        }
        if (dependencies.affects(issue.file())) {
            return true;
        }
        for (FindingEvidence.Origin site : issue.evidence().origins()) {
            if (dependencies.affects(site.file())) {
                return true;
            }
        }
        return false;
    }

    public boolean incompleteUsages(Path declaration) {
        return globalGap() || !missing.isEmpty() && dependencies.affectsUsages(declaration);
    }

    public boolean partial() {
        return missingInputs() || !reasons.isEmpty();
    }

    public boolean incompleteBody(Path file, int line) {
        IncompleteMethod fragment = incompleteMethods.get(file);
        return fragment != null && fragment.contains(line);
    }

    public List<String> limitations(Violation issue) {
        if (gaps.isEmpty() && incompleteMethods.isEmpty()) {
            return List.of();
        }
        Set<String> causes = new java.util.TreeSet<>();
        limitations(FindingEvidence.Origin.of(issue), causes);
        for (FindingEvidence.Origin site : issue.evidence().origins()) {
            limitations(site, causes);
        }
        return List.copyOf(causes);
    }

    public void limitations(FindingEvidence.Origin site, Set<String> causes) {
        if (incompleteBody(site.file(), site.line())) {
            causes.add("Восстановлен неполный метод");
            return;
        }
        for (Gap gap : gaps.getOrDefault(site.file(), Set.of())) {
            if (gap.overlaps(site)) {
                causes.add(gap.column() == 0 ? "Ошибка разбора Java" : gap.reason());
            }
        }
    }

    public boolean limited(Path file, int line) {
        if (incompleteBody(file, line)) {
            return true;
        }
        for (Gap gap : gaps.getOrDefault(file, Set.of())) {
            if (gap.start() <= line && line <= gap.end()) {
                return true;
            }
        }
        return false;
    }

    /** Первые пять примеров есть в кратком отчёте. В подробном приводим и остальные координаты. */
    public List<String> dependencyDetails() {
        List<String> details = new ArrayList<>();
        missingModels.stream().sorted().skip(5).forEach(model -> details.add("Недоступная модель · " + model));
        missing.stream().sorted().skip(5).forEach(name -> details.add("Недоступная зависимость · " + name));
        return List.copyOf(details);
    }

    public List<String> summary() {
        List<String> result = new ArrayList<>();
        if (!failedFiles.isEmpty()) {
            String examples = String.join(", ", failedFiles.stream().map(Path::getFileName)
                    .map(Path::toString).sorted().limit(5).toList());
            result.add("Не удалось разобрать файлов · " + failedFiles.size() + " (" + examples + ")");
        }
        for (JavaParseDiagnostic diagnostic : diagnostics) {
            String status = diagnostic.recovered() ? "Частично восстановлен синтаксис Java" : "Ошибка разбора Java";
            result.add(status + " · " + diagnostic.description());
        }
        if (!missing.isEmpty()) {
            result.add("Недоступные зависимости · " + missing.size() + " ("
                    + String.join(", ", missing.stream().sorted().limit(5).toList()) + ")");
        }
        if (!reasons.isEmpty()) {
            result.add("Неполная проверка · " + String.join(", ", reasons.stream().sorted().toList()));
        }
        return List.copyOf(result);
    }
}
