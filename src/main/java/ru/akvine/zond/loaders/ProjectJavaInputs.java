package ru.akvine.zond.loaders;

import ru.akvine.zond.models.ScanOptions;

import java.nio.file.Path;
import java.util.Set;
import java.util.function.Predicate;

/** Отчёт не включает находки из каталогов сборки, но для разрешения типов нужны результаты генераторов. */
public final class ProjectJavaInputs implements Predicate<Path> {
    private static final Set<String> GENERATED = Set.of("generated-test-sources", "generated-src",
            "generated-sources", "generatedSources", "generatedTestSources", "generated-sources-tests",
            "generated-test", "generated-code", "gen", "kapt", "ksp", "jooq", "querydsl", "wsimport",
            "xjc", "protobuf", "protoc", "openapi", "openapi-generator", "avro", "antlr", "delombok");
    private final Path root;
    private final ScanOptions options;
    private final boolean allBuildSources;

    public ProjectJavaInputs(Path root, ScanOptions options, boolean allBuildSources) {
        this.root = root;
        this.options = options;
        this.allBuildSources = allBuildSources;
    }

    @Override
    public boolean test(Path file) {
        if (!options.includes(root, file)) {
            return false;
        }
        if (allBuildSources || !options.isBuildOutput(root, file)) {
            return true;
        }
        Path relative = root.relativize(file);
        boolean output = false;
        for (int position = 0; position < relative.getNameCount() - 1; position++) {
            String name = relative.getName(position).toString();
            if (!output) {
                output = GeneratedImplementations.isBuildDirectory(name);
            } else if (name.equals("src")) {
                break;
            } else if (GeneratedImplementations.isGeneratedDirectory(name) || GENERATED.contains(name)) {
                return true;
            }
        }
        // Точные копии и форматирование учитывает SourceCopyPlan. Изменённый снимок старой сборки
        // не должен добавлять вторую, несовместимую версию класса в граф вызовов.
        return SourceCopyPlan.candidate(root, file)
                .filter(candidate -> candidate.formatter() || candidate.identical(file)).isPresent();
    }
}
