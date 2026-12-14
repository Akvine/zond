package ru.akvine.zond.loaders;

import com.github.javaparser.ast.CompilationUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.SourceFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SourceBatchParserTest {
    @Test
    public void oneParserPerWorkerReadsEachInputOnceInOriginalOrder() {
        List<Path> files = IntStream.range(0, 256).mapToObj(index -> Path.of(index + ".java")).toList();
        AtomicInteger created = new AtomicInteger();
        AtomicInteger read = new AtomicInteger();
        SourceBatchParser batch = new SourceBatchParser(() -> {
            created.incrementAndGet();
            Thread owner = Thread.currentThread();
            return file -> {
                assertThat(Thread.currentThread()).isSameAs(owner);
                read.incrementAndGet();
                return Optional.of(new CompilationUnit().setStorage(file));
            };
        });

        LoadResult result = batch.parse(files, 4);

        assertThat(created.get()).isEqualTo(4);
        assertThat(read.get()).isEqualTo(files.size());
        assertThat(result.failedFiles()).isEmpty();
        assertThat(result.sources()).extracting(SourceFile::path).containsExactlyElementsOf(files);
        assertThat(result.sources()).allSatisfy(source ->
                assertThat(source.unit().getStorage().orElseThrow().getPath())
                        .isEqualTo(source.path().toAbsolutePath()));
    }

    @Test
    public void workerCountNeverExceedsInputSize() {
        AtomicInteger created = new AtomicInteger();
        SourceBatchParser batch = new SourceBatchParser(() -> {
            created.incrementAndGet();
            return file -> Optional.empty();
        });

        assertThat(batch.parse(List.of(), 64).sources()).isEmpty();
        assertThat(created.get()).isZero();
        List<Path> files = List.of(Path.of("B.java"), Path.of("A.java"));
        assertThat(batch.parse(files, 64).failedFiles()).containsExactlyElementsOf(files);
        assertThat(created.get()).isEqualTo(2);
        assertThat(batch.parse(files, 0).failedFiles()).containsExactlyElementsOf(files);
        assertThat(created.get()).isEqualTo(3);
    }

    @Test
    public void internalWorkerFailureIsNotReportedAsAnInvalidSourceFile() {
        SourceBatchParser batch = new SourceBatchParser(() -> file -> {
            throw new IllegalStateException("failure");
        });
        List<Path> files = List.of(Path.of("A.java"), Path.of("B.java"));
        assertThatThrownBy(() -> batch.parse(files, 2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("failure");
    }

    @Test
    public void syntaxErrorsAndCommentsDoNotLeakBetweenInputs(@TempDir Path root) throws IOException {
        Path first = Files.writeString(root.resolve("A.java"), "// first\nclass A {}");
        Path broken = Files.writeString(root.resolve("B.java"), "class B {");
        Path next = Files.writeString(root.resolve("C.java"), "class C {}");
        Path otherBroken = Files.writeString(root.resolve("D.java"), "class ???");
        Path last = Files.writeString(root.resolve("E.java"), "// last\nclass E {}");

        for (boolean incremental : List.of(false, true)) {
            FileSystemSourceLoader loader = new FileSystemSourceLoader();
            ReflectionTestUtils.setField(loader, "incremental", incremental);
            for (int threads : List.of(1, 3)) {
                LoadResult result = loader.load(root, file -> true, List.of(), threads);
                assertThat(result.failedFiles()).containsExactly(broken, otherBroken);
                assertThat(result.sources()).extracting(SourceFile::path).containsExactly(first, next, last);
                CompilationUnit middle = result.sources().get(1).unit();
                assertThat(middle.getAllComments()).isEmpty();
                assertThat(middle.getType(0).getBegin().orElseThrow().line).isOne();
                CompilationUnit end = result.sources().getLast().unit();
                assertThat(end.getAllComments()).hasSize(1);
                assertThat(end.getAllComments().getFirst().getContent().trim()).isEqualTo("last");
                assertThat(end.getType(0).getBegin().orElseThrow().line).isEqualTo(2);
            }
        }
    }
}
