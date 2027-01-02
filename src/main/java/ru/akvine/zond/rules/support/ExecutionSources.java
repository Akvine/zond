package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;

import java.nio.file.Path;
import java.util.List;

/** Принадлежность файла к набору исходников не зависит от того, какие находки видны в отчёте. */
public final class ExecutionSources {
    public enum SourceSet {
        APPLICATION, APPLICATION_WITHOUT_TESTS, TEST
    }

    private static final DataKey<SourceSet> ORIGIN = new DataKey<>() {};

    private ExecutionSources() {
    }

    public static void register(Path root, List<SourceFile> files, ScanOptions options) {
        for (SourceFile source : files) {
            SourceSet origin = options.isTestFile(root, source.path()) ? SourceSet.TEST
                    : options.skipTests() ? SourceSet.APPLICATION_WITHOUT_TESTS : SourceSet.APPLICATION;
            source.unit().setData(ORIGIN, origin);
            source.unit().getTypes().forEach(TestClasses::index);
        }
    }

    public static boolean test(SourceFile source) {
        CompilationUnit unit = source.unit();
        if (unit.containsData(ORIGIN)) {
            return unit.getData(ORIGIN) == SourceSet.TEST;
        }
        // Прямые вызовы правил, в том числе из JUnit, могут не иметь Scanner.
        return TestPaths.isTest(source.path());
    }

    public static boolean testsExcluded(SourceFile source) {
        CompilationUnit unit = source.unit();
        return unit.containsData(ORIGIN) && unit.getData(ORIGIN) == SourceSet.APPLICATION_WITHOUT_TESTS;
    }

    public static boolean test(Node node) {
        CompilationUnit unit = node.findCompilationUnit().orElse(null);
        return unit != null && unit.containsData(ORIGIN) ? unit.getData(ORIGIN) == SourceSet.TEST : TestClasses.isInside(node);
    }
}
