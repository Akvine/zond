package ru.akvine.zond.rules.flow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE;

public class JmixSelectionPrecisionTest extends JmixScreenFixture {
    private static final String XML = """
            <data><collection id="rows"><loader id="loader"/></collection></data>
            <layout>
                <dataGrid id="grid" dataContainer="rows">
                    <actions><action id="delete" type="remove"/><action id="open"/></actions>
                </dataGrid>
                <dataGrid id="other"/>
            </layout>
            """;
    private static final String FIELDS = """
            @Autowired private DataGrid<String> grid;
            @Autowired private DataGrid<String> other;
            @Autowired private CollectionLoader<String> loader;
            """;

    @Test
    public void trustsOnlyTheActionBoundToThisGrid(@TempDir Path directory) throws IOException {
        String code = FIELDS + """
                public static class ActionPerformedEvent {}
                @Subscribe("grid.delete")
                public void remove(ActionPerformedEvent event) {
                    grid.getSingleSelected().trim();
                    Runnable later = () -> grid.getSingleSelected().trim();
                }
                @Subscribe("grid.open")
                public void open(ActionPerformedEvent event) { grid.getSingleSelected().trim(); }
                @Subscribe("grid.delete")
                public void wrongTable(ActionPerformedEvent event) { other.getSingleSelected().trim(); }
                @Subscribe("grid.delete")
                public void called(ActionPerformedEvent event) { grid.getSingleSelected().trim(); }
                public void invoke(ActionPerformedEvent e) { called(e); }
                """;
        assertThat(screen(directory, XML, code, POSSIBLE_NULL_DEREFERENCE))
                .containsExactlyInAnyOrder("remove", "open", "wrongTable", "called");
        assertThat(screen(directory, XML, code.replace("Runnable later", "grid.deselectAll(); Runnable later"),
                POSSIBLE_NULL_DEREFERENCE)).containsExactlyInAnyOrder("remove", "remove", "open", "wrongTable", "called");
    }

    @Test
    public void followsEveryCallAndStopsAtDeferredActionsAndRefreshes(@TempDir Path directory) throws IOException {
        String code = FIELDS + """
                private boolean valid() {
                    if (grid.getSingleSelected() == null) { return false; }
                    return !name().isEmpty();
                }
                private String name() { return grid.getSingleSelected().trim(); }
                public void first() {
                    if (!valid()) { return; }
                    grid.getSingleSelected().trim();
                    check();
                    Runnable later = () -> deferred();
                    shared();
                }
                public void second(boolean disabled) {
                    shared();
                    if (disabled || grid.getSingleSelected() == null) { return; }
                    check();
                }
                private void check() { grid.getSingleSelected().trim(); inner(); }
                private void inner() { grid.getSingleSelected().trim(); }
                private void deferred() { grid.getSingleSelected().trim(); }
                private void shared() { grid.getSingleSelected().trim(); }
                public void refresh() {
                    if (!valid()) { return; }
                    loader.load();
                    grid.getSingleSelected().trim();
                }
                public void incomplete(boolean disabled) {
                    if (!valid() && disabled) { return; }
                    grid.getSingleSelected().trim();
                }
                """;
        assertThat(screen(directory, XML, code, POSSIBLE_NULL_DEREFERENCE))
                .containsExactlyInAnyOrder("deferred", "shared", "refresh", "incomplete");
    }

    @Test
    public void groupsOnlyAdjacentUnconditionalReads(@TempDir Path directory) throws IOException {
        String code = FIELDS + """
                public static class Row {
                    public void setId(int id) {}
                    public void setName(String name) {}
                }
                public void fill(Row target) {
                    target.setId(grid.getSingleSelected().getBytes().length);
                    target.setName(grid.getSingleSelected().getClass().getName());
                    target.setId(grid.getSingleSelected().length());
                }
                public void maybe(Row target, boolean accept) {
                    target.setName(accept ? grid.getSingleSelected().getClass().getName() : "");
                    target.setId(grid.getSingleSelected().length());
                }
                """;
        assertThat(screen(directory, XML, code, POSSIBLE_NULL_DEREFERENCE))
                .containsExactlyInAnyOrder("fill", "fill", "maybe", "maybe");
    }
}
