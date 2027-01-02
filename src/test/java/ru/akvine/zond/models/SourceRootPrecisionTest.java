package ru.akvine.zond.models;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;
import ru.akvine.zond.rules.support.ExecutionSources;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class SourceRootPrecisionTest {
    private static final ScanOptions MAIN = ScanOptions.defaults().withSkipTests(true);

    @ParameterizedTest
    @ValueSource(strings = {"test", "tests", "integrationTest", "javatests", "it", "e2e", "testFixtures"})
    public void packageSegmentsDoNotChangeTheSourceSet(String part, @TempDir Path directory) {
        Path sourceRoot = directory.resolve("module/src/main/java");
        Path file = sourceRoot.resolve("org/vendor/" + part + "/core/Scope.java");
        assertThat(MAIN.includes(directory, file)).isTrue();
        assertThat(MAIN.includes(sourceRoot, file)).isTrue();
        assertThat(MAIN.isTestFile(directory, file)).isFalse();
        assertThat(TestPaths.isTest(directory.relativize(file))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"src/test/java/org/app/T.java", "engine/src/testFixtures/java/org/app/F.java",
            "other/src/contractTest/kotlin/X.kt", "library/javatests/net/Example.java",
            "src/test/resources/project/src/main/java/test/Example.java", "tests/inner/src/main/java/Data.java"})
    public void priorTestRootsStillApplyToNestedSamples(String path, @TempDir Path directory) {
        Path file = directory.resolve(path);
        assertThat(MAIN.includes(directory, file)).isFalse();
        assertThat(MAIN.withSkipTests(false).includes(directory, file)).isTrue();
        assertThat(TestPaths.isTest(Path.of(path))).isTrue();
    }

    @Test
    public void resourceConventionsStayDistinctFromJavaPackages(@TempDir Path directory) {
        assertThat(TestPaths.isTest(Path.of("src/main/resources/test/config.yml"))).isTrue();
        assertThat(TestPaths.isTest(Path.of(".github/workflows/image/config.yml"))).isTrue();
        assertThat(MAIN.includes(directory, directory.resolve(".github/workflows/test.yml"))).isTrue();
        Path root = directory.resolve("test");
        assertThat(MAIN.isTestFile(root, root.resolve("src/main/java/Service.java"))).isFalse();
        assertThat(MAIN.includes(directory, directory.resolve("src/main/kotlin/company/test/Tools.kt"))).isTrue();
    }

    @Test
    public void loadingAndDiagnosticsAgreeWhenTestsAreIncluded(@TempDir Path directory) throws IOException {
        String code = """
                package com.example.test;
                import java.util.Optional;
                public class Lookup {
                    public String read(Optional<String> result) {
                        return result.get();
                    }
                }
                """;
        Path main = directory.resolve("library/src/main/java/com/example/test/Lookup.java");
        Path helper = directory.resolve("library/src/test/java/com/example/test/Helper.java");
        Files.createDirectories(main.getParent());
        Files.createDirectories(helper.getParent());
        Files.writeString(main, code);
        Files.writeString(helper, code.replace("Lookup", "Helper"));
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        List<SourceFile> onlyMain = loader.load(directory, path -> MAIN.includes(directory, path), List.of()).sources();
        assertThat(onlyMain).extracting(SourceFile::path).containsExactly(main);
        List<SourceFile> all = loader.load(directory, path -> true, List.of()).sources();
        ExecutionSources.register(directory, all, MAIN.withSkipTests(false));
        assertThat(all).hasSize(2);
        for (SourceFile source : all) {
            boolean test = source.path().equals(helper);
            assertThat(ExecutionSources.test(source)).isEqualTo(test);
            assertThat(new OptionalMisuseRule().checkProject(List.of(source))).singleElement().satisfies(issue -> {
                assertThat(issue.message().contains("в тесте")).isEqualTo(test);
            });
        }
    }
}
