package ru.akvine.zond.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import ru.akvine.zond.loaders.GitBranches;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;

import static org.assertj.core.api.Assertions.assertThat;

public class BranchMenuTest {
    private static final GitBranches.Catalog REPOSITORY = new GitBranches.Catalog(
            List.of("feature/orders", "main", "origin/main"), "main", "origin/main");
    private static final GitBranches.Catalog MANY_BRANCHES = new GitBranches.Catalog(
            List.of("feature/a", "feature/b", "feature/c", "feature/d", "main", "origin/main"), "main", "origin/main");

    @Test
    public void offersAutomaticBaseAndExplicitRemoteBranch() {
        assertThat(menu("1", "1").choose(REPOSITORY)).contains(new BranchMenu.Selection("feature/orders", ""));
        assertThat(menu("1", "3").choose(REPOSITORY)).contains(new BranchMenu.Selection("feature/orders", "origin/main"));
    }

    @Test
    public void skipsAutomaticChoiceWhenThereIsNoDistinctSuggestedBase() {
        GitBranches.Catalog repository = new GitBranches.Catalog(List.of("main", "release"), "main", "main");
        assertThat(menu("1", "1").choose(repository)).contains(new BranchMenu.Selection("main", "release"));
    }

    @Test
    public void supportsManualBaseAndRetriesInvalidReferences() {
        assertThat(menu("1", "4", "feature/orders", "not a reference", "HEAD~2").choose(REPOSITORY))
                .contains(new BranchMenu.Selection("feature/orders", "HEAD~2"));
    }

    @Test
    public void cancellationAtAnyStepLeavesTheSelectionEmpty() {
        assertThat(menu("4").choose(REPOSITORY)).isEmpty();
        assertThat(menu("1", "5").choose(REPOSITORY)).isEmpty();
        assertThat(menu("1", "4", "").choose(REPOSITORY)).isEmpty();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    public void displaysOnlyRequestedPagesAndMarksCurrentBranch(CapturedOutput output) {
        assertThat(paged("#3", "3").choose(MANY_BRANCHES)).isEmpty();
        assertThat(output.getOut()).contains("Страница 1 из 3", "Страница 3 из 3", "1. main (текущая)")
                .doesNotContain("feature/c", "feature/d");
    }

    @Test
    public void pagesBranchAndBaseIndependentlyAndSkipsSelectedBranch() {
        assertThat(paged("n", "1", "n", "2").choose(MANY_BRANCHES))
                .contains(new BranchMenu.Selection("feature/c", "feature/d"));
        assertThat(paged("#3", "p", "2", "#3", "2").choose(MANY_BRANCHES))
                .contains(new BranchMenu.Selection("feature/d", "origin/main"));
        assertThat(paged("#3", "1", "n", "1").choose(MANY_BRANCHES))
                .contains(new BranchMenu.Selection("main", "feature/c"));
    }

    @Test
    public void keepsBaseActionsOnLastPartialPage() {
        assertThat(paged("1", "#3", "1").choose(MANY_BRANCHES))
                .contains(new BranchMenu.Selection("feature/a", ""));
        assertThat(paged("1", "#3", "3", "v2").choose(MANY_BRANCHES))
                .contains(new BranchMenu.Selection("feature/a", "v2"));
        assertThat(paged("1", "#3", "4").choose(MANY_BRANCHES)).isEmpty();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    public void shortListsDoNotOfferPageCommands(CapturedOutput output) {
        assertThat(menu("4").choose(REPOSITORY)).isEmpty();
        assertThat(output.getOut()).doesNotContain("Страница", "перейти к странице");
    }

    public BranchMenu paged(String... answers) {
        BranchMenu selection = menu(answers);
        selection.menu().setPageSize("2");
        return selection;
    }

    public BranchMenu menu(String... answers) {
        Queue<String> queue = new ArrayDeque<>(List.of(answers));
        ConsoleInput input = new ConsoleInput() {
            @Override
            public String readLine(String prompt) {
                return queue.remove();
            }
        };
        return new BranchMenu(new ConsoleMenu(input), input);
    }
}
