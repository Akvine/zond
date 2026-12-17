package ru.akvine.zond.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.Queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FolderPickerTest {
    @TempDir
    Path dir;

    @BeforeEach
    public void setUp() throws IOException {
        // В списке: 1 - переход наверх, 2 - alpha, 3 - beta; скрытая папка и файл не показываются
        Files.createDirectories(dir.resolve("alpha/inner"));
        Files.createDirectories(dir.resolve("beta"));
        Files.createDirectories(dir.resolve(".git"));
        Files.writeString(dir.resolve("Main.java"), "class Main {}");
    }

    @Test
    public void zeroSelectsShownFolder() {
        assertThat(pick(false, "0")).contains(dir);
    }

    @Test
    public void numberOpensSubfolder() {
        assertThat(pick(false, "3", "0")).contains(dir.resolve("beta"));
        assertThat(pick(false, "2", "2", "0")).contains(dir.resolve("alpha/inner"));
    }

    @Test
    public void firstItemGoesUp() {
        assertThat(pick(false, "2", "1", "0")).contains(dir);
    }

    @Test
    public void typedPathIsSelectedAtOnce() {
        assertThat(pick(false, "alpha/inner")).contains(dir.resolve("alpha/inner"));
        assertThat(pick(false, "\"" + dir.resolve("beta") + "\"")).contains(dir.resolve("beta"));
        assertThat(pick(false, "Main.java")).contains(dir.resolve("Main.java"));
    }

    @Test
    public void wrongAnswerIsAskedAgain() {
        assertThat(pick(false, "99", "missing", "0")).contains(dir);
    }

    @Test
    public void missingFolderIsAllowedOnlyForNewOnes() {
        assertThat(pick(true, "reports")).contains(dir.resolve("reports"));
    }

    @Test
    public void emptyLineCancels() {
        assertThat(pick(false, "")).isEmpty();
    }

    @Test
    public void endOfInputIsReported() {
        assertThatThrownBy(() -> pick(false)).isInstanceOf(InputClosedException.class);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    public void listsOnlyOnePageAndCanOpenFolderPastTheOldLimit(CapturedOutput output) throws IOException {
        for (int index = 1; index <= 45; index++) {
            Files.createDirectory(dir.resolve("project-%02d".formatted(index)));
        }
        assertThat(pick(false, "#5", "8", "0")).contains(dir.resolve("project-45"));
        assertThat(output.getOut()).contains("Страница 1 из 5", "Страница 5 из 5", "8. project-45")
                .doesNotContain("project-20", ".git");
    }

    @Test
    public void returningToParentRestoresItsPage() {
        assertThat(pickOnePerPage(false, "n", "2", "1", "2", "0")).contains(dir.resolve("beta"));
        assertThat(pickOnePerPage(false, "n", "1", "0")).contains(dir.getParent());
    }

    @Test
    public void boundsPageCommandsAndRejectsNumbersOutsideThePage() {
        assertThat(pickOnePerPage(false, "p", "3", "n", "n", "#999999999999", "2", "0"))
                .contains(dir.resolve("beta"));
        assertThat(pickOnePerPage(false, "N", "P", "2", "0")).contains(dir.resolve("alpha"));
    }

    @Test
    public void stillAcceptsTypedPathsAndCancellationOnLaterPages() {
        assertThat(pickOnePerPage(false, "n", "")).isEmpty();
        assertThat(pickOnePerPage(false, "n", "Main.java")).contains(dir.resolve("Main.java"));
        assertThat(pickOnePerPage(true, "n", "\"p\"")).contains(dir.resolve("p"));
    }

    public Optional<Path> pickOnePerPage(boolean allowNew, String... inputLines) {
        FolderPicker picker = picker(inputLines);
        picker.setPageSize("1");
        return picker.pick(dir, "Выберите папку", allowNew);
    }

    private Optional<Path> pick(boolean allowNew, String... inputLines) {
        return picker(inputLines).pick(dir, "Выберите папку", allowNew);
    }

    public FolderPicker picker(String... inputLines) {
        Queue<String> input = new ArrayDeque<>(List.of(inputLines));
        ConsoleInput consoleInput = new ConsoleInput() {
            @Override
            public String readLine(String prompt) {
                return input.poll();
            }
        };
        return new FolderPicker(consoleInput);
    }
}
