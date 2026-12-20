package ru.akvine.zond.loaders;

import com.github.javaparser.ast.CompilationUnit;
import ru.akvine.zond.models.JavaParseDiagnostic;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.SourceFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** Копии вида module/build/.../src/... сопоставляются только с module/src/... в той же выборке. */
public final class SourceCopyPlan {
    private final List<Path> files;
    private final Map<Path, Candidate> candidates = new HashMap<>();

    public record Candidate(Path original, boolean formatter, boolean generated) {
        public boolean identical(Path copy) {
            try {
                return Files.mismatch(original, copy) == -1;
            } catch (IOException | SecurityException unavailable) {
                // Ошибку чтения должен обработать штатный разборщик с учётом пути каждого файла.
                return false;
            }
        }
    }

    public SourceCopyPlan(Path root, List<Path> files) {
        this.files = files;
        if (files.size() > 1) {
            for (Path file : files) {
                candidate(root, file).ifPresent(copy -> candidates.put(file, copy));
            }
        }
    }

    public static Optional<Candidate> candidate(Path root, Path file) {
        Path relative = root.relativize(file);
        int build = -1;
        boolean formatter = false;
        boolean generated = false;
        for (int i = 0; i < relative.getNameCount() - 1; i++) {
            String part = relative.getName(i).toString();
            if (part.equals("src")) {
                if (build < 0) {
                    break;
                }
                Path module = build == 0 ? root : root.resolve(relative.subpath(0, build));
                Path original = module.resolve(relative.subpath(i, relative.getNameCount()));
                return Optional.of(new Candidate(original, formatter, generated));
            }
            if (build < 0 && GeneratedImplementations.isBuildDirectory(part)) {
                build = i;
            } else if (build >= 0) {
                formatter |= part.equals("spotless-clean");
                generated |= GeneratedImplementations.isGeneratedDirectory(part);
            }
        }
        return Optional.empty();
    }

    /** Генераторы могут добавлять методы или типы, их вывод нужен GeneratedImplementations.merge. */
    public LoadResult parse(Function<List<Path>, LoadResult> parser) {
        if (candidates.isEmpty()) {
            return parser.apply(files);
        }
        Set<Path> included = new HashSet<>(files);
        List<Path> primary = new ArrayList<>(files.size());
        List<Path> deferred = new ArrayList<>();
        for (Path file : files) {
            Candidate candidate = candidates.get(file);
            if (candidate != null && !candidate.generated() && included.contains(candidate.original())
                    && candidate.identical(file)) {
                deferred.add(file);
            } else {
                primary.add(file);
            }
        }
        LoadResult loaded = parser.apply(primary);
        if (deferred.isEmpty()) {
            return loaded;
        }
        // У package-info, module-info и файлов с ошибками нет подтверждённого объявления типа.
        Set<Path> declared = new HashSet<>();
        for (SourceFile source : loaded.sources()) {
            if (!source.unit().getTypes().isEmpty()) {
                declared.add(source.path());
            }
        }
        List<Path> copies = new ArrayList<>();
        List<Path> fallback = new ArrayList<>();
        for (Path path : deferred) {
            if (declared.contains(candidates.get(path).original())) {
                copies.add(path);
            } else {
                fallback.add(path);
            }
        }
        List<JavaParseDiagnostic> diagnostics = new ArrayList<>(loaded.diagnostics());
        List<Path> failedLibraries = new ArrayList<>(loaded.failedLibraries());
        if (!fallback.isEmpty()) {
            LoadResult remaining = parser.apply(fallback);
            loaded.sources().addAll(remaining.sources());
            loaded.sources().sort(Comparator.comparing(SourceFile::path));
            loaded.failedFiles().addAll(remaining.failedFiles());
            loaded.failedFiles().sort(Path::compareTo);
            failedLibraries.addAll(remaining.failedLibraries());
            diagnostics.addAll(remaining.diagnostics());
            diagnostics.sort(Comparator.comparing(JavaParseDiagnostic::file));
        }
        return new LoadResult(loaded.sources(), loaded.failedFiles(), copies, failedLibraries, diagnostics);
    }

    /** После разбора остаются форматированные копии и эквивалентные деревья с разным текстом. */
    public List<Path> separate(List<SourceFile> sources, List<Path> exactCopies) {
        if (candidates.size() == exactCopies.size()) {
            return exactCopies;
        }
        Map<Path, CompilationUnit> originals = new HashMap<>(sources.size());
        for (SourceFile source : sources) {
            originals.put(source.path(), source.unit());
        }
        List<Path> copies = new ArrayList<>(exactCopies);
        sources.removeIf(source -> {
            Candidate candidate = candidates.get(source.path());
            if (candidate == null) {
                return false;
            }
            CompilationUnit original = originals.get(candidate.original());
            if (original == null || !sameDeclarations(original, source.unit())
                    || !candidate.formatter() && !original.equals(source.unit())) {
                return false;
            }
            copies.add(source.path());
            return true;
        });
        if (!exactCopies.isEmpty()) {
            copies.sort(Path::compareTo);
        }
        return List.copyOf(copies);
    }

    public static boolean sameDeclarations(CompilationUnit first, CompilationUnit second) {
        if (first.getTypes().isEmpty()
                || first.getTypes().size() != second.getTypes().size()
                || !first.getPackageDeclaration()
                        .map(p -> p.getNameAsString())
                        .equals(second.getPackageDeclaration().map(p -> p.getNameAsString()))) {
            return false;
        }
        for (int i = 0; i < first.getTypes().size(); i++) {
            if (first.getType(i).getClass() != second.getType(i).getClass()
                    || !first.getType(i).getNameAsString().equals(second.getType(i).getNameAsString())) {
                return false;
            }
        }
        return true;
    }
}
