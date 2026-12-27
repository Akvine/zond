package ru.akvine.zond.loaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanOptions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class JavaSourceFilesPrecisionTest {
    @TempDir
    private Path root;

    @Test
    public void ignoresEmbeddedProjectsInReportsButPreservesGeneratedSourcesAndPackageNames() throws IOException {
        List<Path> excluded = List.of(
                source("build/reports/checks/projects/cart/src/Report.java"),
                source("module/build/test-results/snapshots/Receipt.java"),
                source("module/target/site/examples/Invoice.java"),
                source("module/target/surefire-reports/Result.java"),
                source("target/failsafe-reports/Client.java"),
                source(".git/worktrees/orders/src/Copy.java"));
        List<Path> wanted = List.of(
                source("src/main/java/example/build/reports/Book.java"),
                source("src/main/java/example/target/site/Other.java"),
                source("service/build/generated/sources/main/java/Dto.java"),
                source("target/generated-sources/annotations/Entry.java"),
                source("reports/src/main/java/Report.java"),
                source("src/test/java/example/InvoiceTest.java"));
        ScanOptions options = ScanOptions.defaults();
        List<Path> visited = new ArrayList<>();
        List<Path> selected = JavaSourceFiles.find(root, file -> {
            visited.add(file);
            return options.includes(root, file);
        });
        assertThat(selected).containsExactlyElementsOf(wanted.stream().sorted().toList());
        assertThat(visited).containsExactlyInAnyOrderElementsOf(wanted);
        assertThat(excluded).noneMatch(file -> options.includes(root, file));
    }

    @Test
    public void explicitRootUnderAnExcludedDirectoryIsRespected() throws IOException {
        Path project = root.resolve("build/reports/metrics/sample");
        Path source = source("build/reports/metrics/sample/src/Invoice.java");
        source("build/reports/metrics/sample/build/reports/nested/Report.java");
        ScanOptions options = ScanOptions.defaults();
        assertThat(JavaSourceFiles.find(project, path -> options.includes(project, path))).containsExactly(source);
        assertThat(JavaSourceFiles.find(source, path -> true)).containsExactly(source);
        assertThat(JavaSourceFiles.find(project, path -> false)).isEmpty();
    }

    @Test
    public void keepsGeneratedTypesAndFormatterCopiesWithoutIntroducingStaleClasses() throws IOException {
        Path original = source("service/src/main/java/orders/Cart.java");
        Path formatter = source("service/build/spotless/src/main/java/orders/Cart.java");
        Path oldCopy = source("service/build/archive/src/main/java/orders/Cart.java");
        Files.writeString(oldCopy, "class Sample { void obsolete() {} }");
        Path example = source("build/local-project/example/Sample.java");
        Path generated = source("service/build/generated/sources/annotations/MapperImpl.java");
        Path generatedTests = source("service/target/generated-test-sources/annotations/Stub.java");
        Path tests = source("service/src/test/java/CartTest.java");
        Path custom = source("api/target/custom-codegen/dto/Response.java");
        ScanOptions options = ScanOptions.defaults().withSkipTests(true);
        assertThat(JavaSourceFiles.find(root, new ProjectJavaInputs(root, options, false)))
                .containsExactlyInAnyOrder(original, formatter, generated, generatedTests);
        assertThat(JavaSourceFiles.find(root, new ProjectJavaInputs(root, options, true)))
                .containsExactlyInAnyOrder(original, formatter, generated, generatedTests, oldCopy, custom, example)
                .doesNotContain(tests);
        Path relative = root.resolve("build/local-project");
        assertThat(JavaSourceFiles.find(relative, new ProjectJavaInputs(relative, options, false)))
                .containsExactly(example);
    }

    private Path source(String name) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "class Sample {}");
    }
}
