package ru.akvine.zond.rules.flow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.NULL_IMMUTABLE_INPUT;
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

    private static final String BUTTON_XML = XML.replace("<layout>", "<layout><button action=\"grid.open\"/>");
    private static final String OPEN = FIELDS + """
            private boolean override;
            @Subscribe("grid.open")
            public void open(io.jmix.ui.action.Action.ActionPerformedEvent event) {
                java.util.Map.of("id", grid.getSingleSelected());
            }
            @Install(to = "grid.open", subject = "enabledRule")
            private boolean enabled() { return grid.getSelected().size() == 1; }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"grid.getSelected().size() > 0", "grid.getSelected().size() >= 1",
            "!grid.getSelected().isEmpty()", "grid.getSingleSelected() != null", "grid.getSelected().size() == 1"})
    public void enabledRuleProtectsOnlyTheSelectedComponent(String test, @TempDir Path directory) throws IOException {
        String body = OPEN.replace("grid.getSelected().size() == 1", test);
        assertThat(screen(directory, BUTTON_XML, body, NULL_IMMUTABLE_INPUT)).isEmpty();
        assertThat(screen(directory, BUTTON_XML, body.replace("return ", "return override || "), NULL_IMMUTABLE_INPUT))
                .containsExactly("open");
    }

    @Test
    public void verifiesButtonActionAndInstallTarget(@TempDir Path directory) throws IOException {
        for (String xml : List.of(XML, BUTTON_XML.replace("button ", "button enabled=\"true\" "),
                BUTTON_XML.replace("action id=\"open\"", "action id=\"other\""))) {
            assertThat(screen(directory, xml, OPEN, NULL_IMMUTABLE_INPUT)).as(xml).containsExactly("open");
        }
        for (String source : List.of(OPEN.replace("grid.getSelected()", "other.getSelected()"),
                OPEN.replace("enabledRule", "visibleRule"), OPEN.replace("to = \"grid.open\"", "to = \"grid.delete\""),
                OPEN.replace("@Install(", "@Install(target = Target.DATA_LOADER, "),
                OPEN.replace("== 1", "!= 1"), OPEN.replace("== 1", ">= 0"), OPEN.replace("== 1", "== 0"))) {
            assertThat(screen(directory, BUTTON_XML, source, NULL_IMMUTABLE_INPUT)).as(source).containsExactly("open");
        }
    }

    @Test
    public void bypassesAndChangesInvalidateTheButtonContract(@TempDir Path directory) throws IOException {
        for (String source : List.of(OPEN + "public void invoke() { open(null); }",
                OPEN + "public void run(io.jmix.ui.action.Action a) { a.actionPerform(grid); }",
                OPEN.replace("java.util.Map", "loader.load(); java.util.Map"),
                OPEN.replace("java.util.Map", "grid.deselectAll(); java.util.Map"),
                OPEN.replace("java.util.Map", "Runnable later = () -> java.util.Map"))) {
            assertThat(screen(directory, BUTTON_XML, source, NULL_IMMUTABLE_INPUT)).as(source).containsExactly("open");
        }
    }
}
