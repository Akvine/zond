package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.ResourceFiles;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.DumpFileInProjectRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class FolderTraversalPrecisionTest {
    @TempDir
    public Path directory;

    private ScanContext part(Path root) {
        return new ScanContext(root, List.of(), List.of(), List.of());
    }

    @Test
    public void repeatedModuleDoesNotRepeatFindingsOrSkipAnotherFolder() throws IOException {
        Path first = Files.createDirectories(directory.resolve("first"));
        Path second = Files.createDirectories(directory.resolve("second"));
        Files.createFile(first.resolve("example.hprof"));
        Files.createFile(second.resolve("hs_err_pid123.log"));
        DumpFileInProjectRule rule = new DumpFileInProjectRule();
        List<ScanContext> parts = new ArrayList<>();
        for (int i = 0; i < 147; i++) {
            parts.add(part(first).forModule(List.of(), List.of(), List.of()));
        }
        parts.add(part(first.resolve("src/..")));
        parts.add(part(second));
        assertThat(rule.checkParts(parts)).extracting(Violation::file)
                .containsExactly(first.resolve("example.hprof"), second.resolve("hs_err_pid123.log"));
        assertThat(rule.checkParts(List.of())).isEmpty();
    }

    @Test
    public void limitCountsOnlyIncludedFilesAndPrunesBuildDirectories() throws IOException {
        Path skipped = Files.createDirectories(directory.resolve("target/generated"));
        Files.createFile(skipped.resolve("build.log"));
        Path deep = Files.createDirectories(directory.resolve("docs/more"));
        Files.createFile(deep.resolve("details.log"));
        Files.createFile(directory.resolve("readme.txt"));
        Path visible = Files.createFile(directory.resolve("app.log"));
        assertThat(ResourceFiles.list(directory, Set.of("target"), file -> file.toString().endsWith(".log"), 2, 1))
                .containsExactly(visible);
        assertThat(ResourceFiles.list(directory, Set.of("target"), file -> true, 6, 0)).isEmpty();
    }
}
