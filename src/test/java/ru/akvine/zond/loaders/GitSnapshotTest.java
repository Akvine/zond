package ru.akvine.zond.loaders;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class GitSnapshotTest {
    @TempDir
    private Path repository;

    @BeforeEach
    public void init() throws Exception {
        assumeTrue(GitCommand.run(repository, "--version").isPresent(), "Git не установлен");
        git("init", "--quiet");
        git("config", "core.autocrlf", "false");
        git("config", "core.hooksPath", "unused-hooks");
    }

    @Test
    public void readsCommittedModuleWithoutChangingIndexOrWorkingTree() throws Exception {
        Path module = Files.createDirectories(repository.resolve("нужный модуль"));
        Path source = module.resolve("Имя файла.java");
        Files.writeString(source, "class Before {}\n");
        Files.writeString(module.resolve("build.gradle"), "plugins {}");
        Files.writeString(module.resolve(".gitattributes"), "*.java export-ignore\n");
        Files.writeString(repository.resolve("Other.java"), "class Other {}");
        git("add", "-A");
        String commit = commit();
        String branch = git("symbolic-ref", "HEAD");
        Files.writeString(source, "class Staged {}");
        git("add", "-A");
        String index = git("write-tree");
        Files.writeString(source, "class Unstaged {}");
        Files.writeString(module.resolve("Untracked.java"), "class Untracked {}");

        Path root;
        try (GitSnapshot snapshot = GitSnapshot.open(module, commit, file -> file.toString().endsWith(".java"))) {
            root = snapshot.root();
            assertThat(root).isDirectoryContaining("glob:**.java");
            assertThat(Files.readString(root.resolve(source.getFileName()))).isEqualTo("class Before {}\n");
            assertThat(root.resolve("build.gradle")).doesNotExist();
            assertThat(root.resolve("Other.java")).doesNotExist();
            assertThat(root.resolve("Untracked.java")).doesNotExist();
        }
        assertThat(root).doesNotExist();
        assertThat(Files.readString(source)).isEqualTo("class Unstaged {}");
        assertThat(git("symbolic-ref", "HEAD")).isEqualTo(branch);
        assertThat(git("write-tree")).isEqualTo(index);
    }

    @Test
    public void streamsEmptyAndLargeBlobsAndSkipsLinksAndSubmodules() throws Exception {
        byte[] binary = new byte[200_000];
        for (int i = 0; i < binary.length; i++) {
            binary[i] = (byte) i;
        }
        Path directory = Files.createDirectories(repository.resolve("nested/src"));
        Files.write(directory.resolve("bytes"), binary);
        Files.write(directory.resolve("empty"), new byte[0]);
        Files.writeString(directory.resolve("tail"), "end\n");
        git("add", "-A");
        String initial = commit();
        git("update-index", "--add", "--cacheinfo", "160000," + initial + ",module");
        git("update-index", "--add", "--cacheinfo", "120000," + git("rev-parse", ":nested/src/tail") + ",link");
        git("update-index", "--chmod=+x", "nested/src/tail");
        try (GitSnapshot snapshot = GitSnapshot.open(repository, commit())) {
            Path src = snapshot.root().resolve("nested/src");
            assertThat(Files.readAllBytes(src.resolve("bytes"))).isEqualTo(binary);
            assertThat(Files.size(src.resolve("empty"))).isZero();
            assertThat(Files.readString(src.resolve("tail"))).isEqualTo("end\n");
            assertThat(snapshot.root().resolve("link")).doesNotExist();
            assertThat(snapshot.root().resolve("module")).doesNotExist();
            assertThat(snapshot.root().resolve(".git")).doesNotExist();
        }
    }

    @Test
    public void rejectsUnknownCommitAndNeverFallsBackToWorkingTree() {
        assertThatThrownBy(() -> GitSnapshot.open(repository, "HEAD")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitSnapshot.open(repository, "1".repeat(40))).isInstanceOf(UncheckedIOException.class);
    }

    @Test
    public void rejectsEscapingAndAmbiguousNames() {
        for (String name : List.of("../Other.java", "pkg/../Other.java", "a/.Git/config", "./file",
                "nested//file", "/outside", "dir\\file", "")) {
            assertThatThrownBy(() -> GitSnapshot.relativePath(name)).as(name)
                    .isInstanceOfAny(IOException.class, IllegalArgumentException.class);
        }
    }

    @Test
    public void neverReplacesExistingFilesWhenNamesCollide() throws IOException {
        Path path = repository.resolve("File.java");
        Files.writeString(path, "existing");
        String id = "a".repeat(40);
        byte[] response = (id + " blob 3\nabc\n").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> GitSnapshot.copyBlob(id, new ByteArrayOutputStream(),
                new ByteArrayInputStream(response), path, new byte[1024])).isInstanceOf(IOException.class);
        assertThat(Files.readString(path)).isEqualTo("existing");
    }

    public String commit() throws Exception {
        return git("-c", "user.name=Zond", "-c", "user.email=zond@example.org",
                "-c", "commit.gpgsign=false", "commit-tree", git("write-tree"), "-m", "snapshot");
    }

    public String git(String... args) throws Exception {
        Process process = GitCommand.command(repository, args).redirectError(ProcessBuilder.Redirect.PIPE).start();
        process.getOutputStream().close();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.exitValue()).as(String.join(" ", args) + " " + error).isZero();
        return output.trim();
    }
}
