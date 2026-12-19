package ru.akvine.zond.loaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class LibraryTypesIndexPrecisionTest {
    @Test
    public void preservesModuleOrderForSplitPackagesAndSharedIndexes(@TempDir Path root) throws IOException {
        Path first = root.resolve("first.jar");
        Path second = root.resolve("second.jar");
        Path third = root.resolve("third.jar");
        LibraryTypes.Index left = index(first, "app/Left", "app/Shared", "app/Outer$Nested", "Default");
        LibraryTypes.Index right = index(second, "app/Right", "app/Shared", "app/Outer/Nested", "Default$Nested");
        LibraryTypes.Index last = index(third, "app/Last", "app/Right");
        LibraryTypes forward = new LibraryTypes(List.of(left, right, last));
        LibraryTypes reverse = new LibraryTypes(List.of(right, left));

        assertThat(forward.jarForClass("app.Left")).contains(first);
        assertThat(forward.jarForClass("app.Right")).contains(second);
        assertThat(forward.jarForClass("app.Last")).contains(third);
        assertThat(reverse.jarForClass("app.Last")).isEmpty();
        assertThat(forward.jarForClass("Default")).contains(first);
        assertThat(forward.jarForClass("Default.Nested")).contains(second);
        assertThat(forward.jarForClass("Default$Nested")).contains(second);
        assertThat(forward.jarForClass("app.Missing")).isEmpty();
        assertThat(forward.jarForClass("other.Shared")).isEmpty();
        assertThat(new LibraryTypes(List.of()).jarForClass("app.Shared")).isEmpty();
        IntStream.range(0, 40).parallel().forEach(iteration -> {
            LibraryTypes module = iteration % 2 == 0 ? forward : reverse;
            Path preferred = iteration % 2 == 0 ? first : second;
            assertThat(module.jarForClass("app.Shared")).contains(preferred);
            assertThat(module.jarForClass("app.Outer.Nested")).contains(preferred);
            assertThat(module.jarForClass("app.Outer$Nested")).contains(preferred);
        });
    }

    @Test
    public void preservesExactBinaryNamesAndIgnoresVersionedEntries(@TempDir Path root) throws IOException {
        Path jar = root.resolve("multi.jar");
        LibraryTypes.Index index = index(jar, "p/Outer/Inner", "p/Outer$Inner", "p/Outer$Inner$1",
                "p/Foo$X", "p/Foo/X", "META-INF/versions/11/p/VersionOnly", "META-INF/versions/11/p/Outer$Inner");
        LibraryTypes types = new LibraryTypes(List.of(index));

        assertThat(index.find("p.Outer$Inner")).isNotNull();
        assertThat(index.find("p.Outer.Inner")).isNull();
        assertThat(index.find("p.Foo.X")).isNotNull();
        assertThat(index.find("p.Foo$X")).isNull();
        assertThat(index.find("p.Outer$Inner$1")).isNotNull();
        assertThat(types.jarForClass("p.Outer.Inner.1")).contains(jar);
        assertThat(types.jarForClass("p.VersionOnly")).isEmpty();
        assertThat(types.jarForClass("META-INF.versions.11.p.VersionOnly")).isEmpty();
    }

    @Test
    public void resolvesNestedBytecodeWithModuleSolver(@TempDir Path root) throws IOException {
        Path jar = root.resolve("nested.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            for (Class<?> type : List.of(LibraryTypesIndexPrecisionTest.class, Dependency.class, Dependency.Nested.class)) {
                String resource = type.getName().replace('.', '/') + ".class";
                try (InputStream input = type.getResourceAsStream("/" + resource)) {
                    output.putNextEntry(new JarEntry(resource));
                    input.transferTo(output);
                    output.closeEntry();
                }
            }
        }
        ProjectTypeSolver solver = new ProjectTypeSolver(List.of(jar));
        String canonical = Dependency.Nested.class.getCanonicalName();
        assertThat(solver.jarForClass(Dependency.Nested.class.getName())).contains(jar);
        assertThat(solver.solver().solveType(canonical).getQualifiedName()).isEqualTo(canonical);
        assertThat(solver.solver().tryToSolveType(canonical + "Missing").isSolved()).isFalse();
    }

    private LibraryTypes.Index index(Path jar, String... entries) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            for (String entry : entries) {
                output.putNextEntry(new JarEntry(entry + ".class"));
                output.closeEntry();
            }
        }
        return new LibraryTypes.Index(jar);
    }

    public static final class Dependency {
        public static final class Nested {
        }
    }
}
