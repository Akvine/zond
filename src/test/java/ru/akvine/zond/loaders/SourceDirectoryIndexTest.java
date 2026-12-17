package ru.akvine.zond.loaders;

import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.TypeDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.SourceFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class SourceDirectoryIndexTest {
    public static final class CountingUnit extends CompilationUnit {
        public final AtomicInteger reads = new AtomicInteger();

        @Override
        public NodeList<TypeDeclaration<?>> getTypes() {
            reads.incrementAndGet();
            return super.getTypes();
        }
    }

    @Test
    public void parallelMissesReadEachFilesTopLevelDeclarationsOnce(@TempDir Path directory) throws IOException {
        Path file = Files.createFile(directory.resolve("Container.java"));
        CountingUnit unit = new CountingUnit();
        unit.addClass("ExtraClass");
        unit.reads.set(0);
        SourceTree tree = new SourceTree(List.of(new SourceFile(file, unit)), new ParserConfiguration());
        SourceRootTypeSolver solver = new SourceRootTypeSolver(directory, tree);
        long solved = IntStream.range(0, 100).parallel()
                .filter(index -> solver.tryToSolveType("Missing" + index).isSolved()).count();
        assertThat(solved).isZero();
        assertThat(unit.reads.get()).isOne();
        assertThat(tree.unitsDeclaring(directory, "ExtraClass")).containsExactly(unit);
    }

    @Test
    public void directFileWinsButAnotherFileCanDeclareTheRequestedNestedType(@TempDir Path directory)
            throws IOException {
        Path direct = Files.writeString(directory.resolve("Outer.java"), "class Outer { class Direct {} }");
        Path other = Files.writeString(directory.resolve("Other.java"), "class Outer { class Alternative {} }");
        SourceTree tree = new SourceTree(List.of(), new ParserConfiguration());
        SourceRootTypeSolver solver = new SourceRootTypeSolver(directory, tree);
        assertThat(solver.findInDirectory(directory, new String[]{"Outer"}, 0))
                .containsSame(tree.unit(direct).orElseThrow().getType(0));
        assertThat(solver.findInDirectory(directory, new String[]{"Outer", "Alternative"}, 0)
                .flatMap(TypeDeclaration::findCompilationUnit)).containsSame(tree.unit(other).orElseThrow());
        assertThat(tree.unitsDeclaring(directory, "Outer")).hasSize(2);
        assertThat(tree.unitsDeclaring(directory, "Alternative")).isEmpty();
    }
}
