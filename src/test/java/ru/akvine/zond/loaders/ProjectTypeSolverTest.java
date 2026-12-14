package ru.akvine.zond.loaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

public class ProjectTypeSolverTest {
    @Test
    public void libraryLookupUsesClasspathOrderAndSurvivesMissingEntries(@TempDir Path root) throws IOException {
        Path first = createLibrary(root.resolve("z.jar"));
        Path second = createLibrary(root.resolve("a.jar"));
        String name = ProjectTypeSolverTest.class.getName();
        ProjectTypeSolver solver = new ProjectTypeSolver(List.of(first, second));

        assertThat(solver.jarForClass(name)).contains(first);
        assertThat(solver.jarForClass("absent.Class")).isEmpty();
        assertThat(new ProjectTypeSolver(List.of(second, first)).jarForClass(name)).contains(second);
    }

    public Path createLibrary(Path jar) throws IOException {
        String resource = ProjectTypeSolverTest.class.getName().replace('.', '/') + ".class";
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar));
                InputStream bytes = ProjectTypeSolverTest.class.getResourceAsStream("/" + resource)) {
            output.putNextEntry(new JarEntry(resource));
            bytes.transferTo(output);
            output.closeEntry();
        }
        return jar;
    }
}
