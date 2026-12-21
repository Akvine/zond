package ru.akvine.zond.loaders;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.models.JavaParseDiagnostic;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.ModuleClasspath;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.rules.support.Types;

@Component
public class FileSystemSourceLoader implements SourceLoader {
    /**
     * Решатель типов, с которым разобран файл: по нему правила находят класс по его имени
     */
    public static final DataKey<TypeSolver> TYPE_SOLVER = new DataKey<>() {};

    private static final String JAVA_EXTENSION = ".java";
    private final IncrementalJava cache = new IncrementalJava();

    @Value("${zond.scan.incremental:true}")
    private boolean incremental = true;

    public long cacheHits() {
        return cache.hits();
    }

    @Override
    public LoadResult load(Path root, Predicate<Path> included, List<Path> classpath, int threads) {
        return load(root, included, classpath, threads, ModuleClasspath.EMPTY);
    }

    @Override
    public LoadResult load(Path root, Predicate<Path> included, List<Path> classpath, int threads,
                           ModuleClasspath modules) {
        if (!Files.exists(root)) {
            throw new IllegalArgumentException("Путь не существует: " + root);
        }

        // Парсер не разрешает имена при чтении. Решатель нужного модуля ставим до первого запроса к AST.
        ProjectTypeSolver initial = new ProjectTypeSolver(modules.modules().isEmpty() ? classpath : List.of());
        SourceCopyPlan plan = new SourceCopyPlan(root, findJavaFiles(root, included));
        LoadResult loaded = plan.parse(files -> parseFiles(files, initial.solver(), threads));
        List<SourceFile> sources = loaded.sources();
        List<Path> copies = GeneratedImplementations.merge(root, sources);
        copies.addAll(plan.separate(sources, loaded.copies()));
        List<Path> failures;
        if (modules.modules().isEmpty()) {
            attachIndexes(sources, initial);
            initial.addSources(sources, configuration().setSymbolResolver(new JavaSymbolSolver(initial.solver())));
            failures = initial.failedLibraries();
        } else {
            failures = attachModules(sources, modules, classpath);
        }
        return new LoadResult(sources, loaded.failedFiles(), copies, failures, loaded.diagnostics());
    }

    public List<Path> attachModules(List<SourceFile> sources, ModuleClasspath modules, List<Path> classpath) {
        Map<ModuleClasspath.Scope, List<SourceFile>> groups = new IdentityHashMap<>();
        List<ModuleClasspath.Scope> order = new ArrayList<>();
        for (SourceFile source : sources) {
            ModuleClasspath.Scope scope = modules.forFile(source.path());
            groups.computeIfAbsent(scope, key -> {
                order.add(key);
                return new ArrayList<>();
            }).add(source);
        }
        Map<Path, LibraryTypes.Index> libraries = new HashMap<>();
        Set<Path> failures = new LinkedHashSet<>();
        Map<ModuleClasspath.Scope, List<ProjectDeclarations.Declaration>> types = new IdentityHashMap<>();
        List<ProjectDeclarations.Declaration> all = new ArrayList<>();
        for (ModuleClasspath.Scope scope : order) {
            List<CompilationUnit> units = groups.get(scope).stream().map(SourceFile::unit).toList();
            List<ProjectDeclarations.Declaration> declared = ProjectDeclarations.collect(units);
            types.put(scope, declared);
            all.addAll(declared);
            Types.shareHierarchies(units);
        }
        // Реализация интерфейса может находиться в приложении-потребителе.
        ProjectSubtypes implementations = ProjectSubtypes.ofDeclarations(all);
        // Порядок поиска задаёт исходный список. Множество нужно только для проверки принадлежности.
        Set<Path> explicitClasspath = Set.copyOf(classpath);
        for (ModuleClasspath.Scope scope : order) {
            List<SourceFile> local = groups.get(scope);
            List<Path> jars = new ArrayList<>(classpath);
            jars.addAll(scope.jars());
            ProjectTypeSolver resolver = scope.exported()
                    ? new ProjectTypeSolver(classpath, libraries, scope.jars())
                    : new ProjectTypeSolver(jars, libraries);
            failures.addAll(resolver.failedLibraries());
            List<SourceFile> visible = new ArrayList<>(local);
            List<ProjectDeclarations.Declaration> available = new ArrayList<>(types.get(scope));
            for (Path dependency : scope.sources()) {
                ModuleClasspath.Scope target = modules.modules().get(dependency);
                if (target != null && target != scope) {
                    visible.addAll(groups.getOrDefault(target, List.of()));
                    available.addAll(types.getOrDefault(target, List.of()));
                }
            }
            JavaSymbolSolver symbols = new JavaSymbolSolver(resolver.solver());
            resolver.addSources(visible, configuration().setSymbolResolver(symbols));
            ProjectDeclarations declarations = ProjectDeclarations.ofDeclarations(available);
            // Предположение о версии достаточно для ориентировочного разрешения типов, но не для контракта метода.
            BytecodeContracts contracts = jars.isEmpty() ? null : new BytecodeContracts(
                    name -> resolver.jarForClass(name).filter(path -> !scope.estimated().contains(path)
                            || explicitClasspath.contains(path)));
            SpringPropertyMetadata properties = resolver.properties(scope.estimated(), explicitClasspath);
            for (SourceFile source : local) {
                CompilationUnit unit = source.unit();
                unit.setData(SpringPropertyMetadata.KEY, properties);
                unit.setData(Node.SYMBOL_RESOLVER_KEY, symbols);
                unit.setData(TYPE_SOLVER, resolver.solver());
                attach(unit, contracts, implementations, declarations);
            }
        }
        return List.copyOf(failures);
    }

    public LoadResult parseFiles(List<Path> files, TypeSolver solver, int threads) {
        ParserConfiguration configuration = configuration();
        Set<Path> reusable = incremental ? cache.plan(files) : Set.of();
        List<JavaParseDiagnostic> diagnostics = Collections.synchronizedList(new ArrayList<>());
        Consumer<JavaParseDiagnostic> report = diagnostics::add;
        SourceBatchParser batch = new SourceBatchParser(() -> {
            JavaParser parser = new JavaParser(configuration);
            return file -> parse(file, parser, solver, reusable.contains(file), report);
        });
        LoadResult parsed = batch.parse(files, threads);
        diagnostics.sort(Comparator.comparing(JavaParseDiagnostic::file));
        return new LoadResult(parsed.sources(), parsed.failedFiles(), parsed.copies(), parsed.failedLibraries(), diagnostics);
    }

    public void attachIndexes(List<SourceFile> sources, ProjectTypeSolver typeSolver) {
        List<CompilationUnit> parsed = sources.stream().map(SourceFile::unit).toList();
        List<ProjectDeclarations.Declaration> types = ProjectDeclarations.collect(parsed);
        ProjectSubtypes subtypes = ProjectSubtypes.ofDeclarations(types);
        ProjectDeclarations declarations = ProjectDeclarations.ofDeclarations(types);
        Types.shareHierarchies(parsed);
        List<Path> jars = typeSolver.jars();
        BytecodeContracts bytecode = jars.isEmpty() ? null : new BytecodeContracts(typeSolver::jarForClass);
        SpringPropertyMetadata properties = typeSolver.properties(Set.of(), Set.of());
        for (SourceFile source : sources) {
            source.unit().setData(SpringPropertyMetadata.KEY, properties);
            attach(source.unit(), bytecode, subtypes, declarations);
        }
    }

    public void attach(CompilationUnit unit, BytecodeContracts contracts, ProjectSubtypes subtypes,
                       ProjectDeclarations declarations) {
        ImportName.prepare(unit);
        TypeImports.install(unit);
        if (contracts != null) {
            unit.setData(BytecodeContracts.KEY, contracts);
        }
        unit.setData(ProjectSubtypes.KEY, subtypes);
        unit.setData(ProjectDeclarations.KEY, declarations);
    }

    // У Spotless внутри build ещё раз встречается src/main/java. В индексе не должно
    // появиться две реализации одного класса лишь из-за запуска форматтера.
    public static List<Path> separateCopies(Path root, List<SourceFile> sources) {
        SourceCopyPlan plan = new SourceCopyPlan(root, sources.stream().map(SourceFile::path).toList());
        return plan.separate(sources, List.of());
    }

    public static boolean sameDeclarations(CompilationUnit first, CompilationUnit second) {
        return SourceCopyPlan.sameDeclarations(first, second);
    }

    public Optional<CompilationUnit> parse(Path file, JavaParser parser, TypeSolver solver, boolean reusable) {
        // Без канала диагностики допускается только строгий разбор.
        return parse(file, parser, solver, reusable, null);
    }

    public Optional<CompilationUnit> parse(Path file, JavaParser parser, TypeSolver solver, boolean reusable,
                                           Consumer<JavaParseDiagnostic> report) {
        JavaParseDiagnostic diagnostic;
        Optional<CompilationUnit> result;
        try {
            ParseResult<CompilationUnit> parsed = reusable ? cache.parseResult(file, parser) : parser.parse(file);
            if (parsed.isSuccessful()) {
                return Optional.of(prepare(parsed.getResult().orElseThrow(), solver));
            }
            if (report == null) {
                return Optional.empty();
            }
            JavaSyntaxRecovery.Attempt attempt = JavaSyntaxRecovery.afterFailure(file, parser, parsed);
            result = attempt.unit().map(unit -> prepare(unit, solver));
            diagnostic = attempt.diagnostic();
        } catch (IOException | RuntimeException | StackOverflowError exception) {
            result = Optional.empty();
            diagnostic = JavaSyntaxRecovery.failure(file, exception);
        }
        if (report != null) {
            report.accept(diagnostic);
        }
        return result;
    }

    private CompilationUnit prepare(CompilationUnit unit, TypeSolver solver) {
        unit.setData(Node.SYMBOL_RESOLVER_KEY, new JavaSymbolSolver(solver));
        unit.setData(TYPE_SOLVER, solver);
        // Настраиваем печать до того, как дерево будут читать несколько потоков.
        AstPrinting.prepare(unit);
        dropTokens(unit);
        return unit;
    }

    /**
     * Разборщик оставляет в каждом узле ссылку на список лексем файла. Правилам лексемы не нужны, а памяти они
     * занимают вдвое больше самого дерева: на проекте в несколько тысяч файлов из-за них кончалась куча.
     * Отключить их в настройках разборщика нельзя - без лексем он не собирает комментарии, - поэтому ссылки
     * убираются после разбора. Строки и колонки узлов при этом сохраняются
     */
    public static void dropTokens(CompilationUnit unit) {
        // Свободные комментарии входят в childNodes. Комментарий, привязанный к узлу,
        // хранится отдельно. Обход не меняет структуру дерева и не требует списка всех узлов.
        unit.walk(node -> {
            clearTokenRange(node);
            node.getComment().ifPresent(FileSystemSourceLoader::clearTokenRange);
        });
    }

    public static void clearTokenRange(Node node) {
        Range range = node.getRange().orElse(null);
        node.setTokenRange(null);
        node.setRange(range);
    }

    public ParserConfiguration configuration() {
        return new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setCharacterEncoding(StandardCharsets.UTF_8);
    }

    public List<Path> findJavaFiles(Path root, Predicate<Path> included) {
        // У обхода уже есть атрибуты файла. Отдельная проверка нужна только для ссылки.
        try (Stream<Path> paths = Files.find(
                root,
                Integer.MAX_VALUE,
                (path, attributes) ->
                        (attributes.isRegularFile() || attributes.isSymbolicLink() && Files.isRegularFile(path))
                                && path.getFileName().toString().endsWith(JAVA_EXTENSION))) {
            return paths.filter(included).sorted().toList();
        } catch (IOException exception) {
            throw new UncheckedIOException("Не удалось прочитать: " + root, exception);
        }
    }
}
