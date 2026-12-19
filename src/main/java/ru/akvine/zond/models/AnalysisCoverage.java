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
    private final Map<Path, Set<Gap>> gaps = new ConcurrentHashMap<>();
    private final Set<String> missing = ConcurrentHashMap.newKeySet();
    private final Set<String> reasons = ConcurrentHashMap.newKeySet();
    private List<Path> failedFiles = List.of();

    public record Gap(int start, int end, String reason) {}

    public void register(SourceFile file) {
        file.unit().setData(PATH, file.path());
    }

    public static java.util.Optional<FindingEvidence.Origin> origin(Node node) {
        return node.findCompilationUnit().filter(unit -> unit.containsData(PATH)).flatMap(unit ->
                node.getBegin().map(position -> new FindingEvidence.Origin(unit.getData(PATH), position.line)));
    }

    public void inputs(LoadResult loaded, Collection<String> unresolved) {
        failedFiles = List.copyOf(loaded.failedFiles());
        missing.addAll(unresolved);
        loaded.failedLibraries().forEach(path -> missing.add(path.toString()));
    }

    public void libraries(ModuleClasspath classpath) {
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
                        ConcurrentHashMap.newKeySet()).add(new Gap(range.begin.line, range.end.line, reason))));
    }

    public boolean missingInputs() {
        return !failedFiles.isEmpty() || !missing.isEmpty();
    }

    public boolean partial() {
        return missingInputs() || !reasons.isEmpty();
    }

    public boolean limited(Path file, int line) {
        for (Gap gap : gaps.getOrDefault(file, Set.of())) {
            if (gap.start() <= line && line <= gap.end()) {
                return true;
            }
        }
        return false;
    }

    public List<String> summary() {
        List<String> result = new ArrayList<>();
        if (!failedFiles.isEmpty()) {
            String examples = String.join(", ", failedFiles.stream().map(Path::getFileName)
                    .map(Path::toString).sorted().limit(5).toList());
            result.add("Не удалось разобрать файлов · " + failedFiles.size() + " (" + examples + ")");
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
