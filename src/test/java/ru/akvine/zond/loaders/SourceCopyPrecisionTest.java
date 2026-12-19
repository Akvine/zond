package ru.akvine.zond.loaders;

import com.github.javaparser.resolution.TypeSolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.SourceFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class SourceCopyPrecisionTest {
    private static final String FILE = "src/main/java/demo/Order.java";
    private static final String CODE = "package demo; class Order { int id; }";

    @TempDir
    public Path root;

    @Test
    public void avoidsParsingExactCopiesAndRetainsTheOriginalReportOrder() throws IOException {
        Path original = write("mod/" + FILE, CODE);
        Path first = write("mod/build/a/" + FILE, CODE);
        Path formatted = write("mod/build/spotless-clean/java/" + FILE, CODE.replace("int", "  int"));
        Path second = write("mod/out/work/" + FILE, CODE);
        Path last = write("mod/target/tool/" + FILE, CODE);
        Path generated = write("mod/target/delombok/" + FILE,
                CODE.replace("int id;", "int id; public int getId() { return id; }"));
        CountingLoader loader = new CountingLoader();

        LoadResult result = loader.load(root, file -> true, List.of(), 3);

        assertThat(loader.parsed).containsExactly(formatted, original, generated);
        assertThat(result.failedFiles()).isEmpty();
        assertThat(result.sources()).extracting(SourceFile::path).containsExactly(original);
        assertThat(result.copies()).containsExactly(generated, first, formatted, second, last);
        assertThat(GeneratedImplementations.getters(result.sources().getFirst().unit().getType(0)))
                .containsEntry("getId", "id");
    }

    @Test
    public void preservesDiagnosticsAndFilesWithoutTypeDeclarations() throws IOException {
        Path invalid = write("src/Broken.java", "class Broken {");
        Path invalidCopy = write("build/mirror/src/Broken.java", "class Broken {");
        Path descriptor = write("src/package-info.java", "package demo;");
        Path descriptorCopy = write("out/format/src/package-info.java", "package demo;");
        Path empty = write("src/Empty.java", "// incomplete");
        Path emptyCopy = write("target/tmp/src/Empty.java", "// incomplete");
        CountingLoader loader = new CountingLoader();

        LoadResult result = loader.load(root);

        assertThat(loader.parsed)
                .containsExactlyInAnyOrder(invalid, invalidCopy, descriptor, descriptorCopy, empty, emptyCopy);
        assertThat(result.failedFiles()).containsExactly(invalidCopy, invalid);
        assertThat(result.sources()).extracting(SourceFile::path)
                .containsExactly(descriptorCopy, empty, descriptor, emptyCopy);
        assertThat(result.copies()).isEmpty();
    }

    @Test
    public void respectsFiltersModuleBoundariesAndExplicitRoots() throws IOException {
        Path original = write("one/" + FILE, CODE);
        Path copy = write("one/build/mirror/" + FILE, CODE);
        Path other = write("two/build/mirror/" + FILE, CODE);
        Path packaged = write("src/main/java/demo/build/mirror/" + FILE, CODE);
        CountingLoader loader = new CountingLoader();

        LoadResult project = loader.load(root);
        assertThat(project.copies()).containsExactly(copy);
        assertThat(project.sources()).extracting(SourceFile::path).containsExactlyInAnyOrder(original, other, packaged);
        LoadResult filtered = loader.load(root, file -> !file.equals(original));
        assertThat(filtered.copies()).isEmpty();
        assertThat(filtered.sources()).extracting(SourceFile::path).containsExactlyInAnyOrder(copy, other, packaged);
        assertThat(loader.load(root.resolve("one/build")).sources()).extracting(SourceFile::path).containsExactly(copy);
        assertThat(loader.load(copy).sources()).extracting(SourceFile::path).containsExactly(copy);
    }

    @Test
    public void rechecksContentEvenWhenFileSizeAndTimestampAreUnchanged() throws IOException {
        Path original = write(FILE, CODE);
        Path mirror = write("build/tool/" + FILE, CODE);
        CountingLoader loader = new CountingLoader();
        assertThat(loader.load(root).copies()).containsExactly(mirror);
        assertThat(loader.parsed).containsExactly(original);

        Files.writeString(mirror, CODE.replace("id", "no"));
        Files.setLastModifiedTime(mirror, Files.getLastModifiedTime(original));
        LoadResult modified = loader.load(root);

        assertThat(modified.copies()).isEmpty();
        assertThat(modified.sources()).extracting(SourceFile::path).containsExactly(mirror, original);
        assertThat(loader.parsed).containsExactly(original, mirror, original);
    }

    @Test
    public void keepsGeneratedInputsAvailableUntilGeneratorMetadataIsMerged() throws IOException {
        Path original = write(FILE, CODE);
        Path generated = write("build/generated/sources/" + FILE, CODE);
        Path alternative = write("target/generated-sources/" + FILE, CODE.replace("id", "key"));
        CountingLoader loader = new CountingLoader();

        LoadResult result = loader.load(root);

        assertThat(loader.parsed).containsExactly(generated, original, alternative);
        assertThat(result.sources()).extracting(SourceFile::path).containsExactly(original, alternative);
        assertThat(result.copies()).containsExactly(generated);
    }

    public Path write(String relative, String code) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, code);
    }

    public static final class CountingLoader extends FileSystemSourceLoader {
        private final List<Path> parsed = new ArrayList<>();

        @Override
        public LoadResult parseFiles(List<Path> files, TypeSolver solver, int threads) {
            parsed.addAll(files);
            return super.parseFiles(files, solver, threads);
        }
    }
}
