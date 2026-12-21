package ru.akvine.zond.rules.flow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class JmixScreenPrecisionTest extends JmixScreenFixture {
    @Test
    public void verifiesColumnsAndHeadersOnTheRightTable(@TempDir Path directory) throws IOException {
        String xml = """
                <data>
                    <collection id="documents"><loader id="documentsLoader"/></collection>
                    <collection id="unbound"/>
                </data>
                <layout>
                    <dataGrid id="grid"><columns><column id="title"/></columns></dataGrid>
                    <dataGrid id="other"><columns><column id="status"/></columns></dataGrid>
                    <tabSheet id="tabs"><tab id="list"/></tabSheet>
                </layout>
                """;
        String code = """
                @Autowired private TabSheet tabs;
                @Autowired private DataGrid<String> grid;
                @Autowired private DataGrid<String> other;
                @Autowired private CollectionContainer<String> documents;
                @Autowired private CollectionContainer<String> unbound;
                private static final String LIST = "list";
                public void known() {
                    tabs.getTab(LIST).trim();
                    grid.getColumn("title").trim();
                    grid.getHeaderRow(0).getCell("title").trim();
                    grid.getDefaultHeaderRow().getCell("title").trim();
                }
                public void created(String name) {
                    grid.addColumn(name, new Object());
                    grid.getColumn(name).trim();
                }
                public void differentId(String name) {
                    grid.addColumn(name, new Object());
                    name = "other";
                    grid.getColumn(name).trim();
                }
                public void differentTable() { grid.getColumn("status").trim(); }
                public void missingTab() { tabs.getTab("any").trim(); }
                public void otherRow() { grid.getHeaderRow(1).toString(); }
                public void removed() {
                    other.removeColumn("status");
                    other.getColumn("status").trim();
                }
                public void missingCell() { grid.getDefaultHeaderRow().getCell("other").trim(); }
                @Install(to = "documentsLoader", target = Target.DATA_LOADER)
                private void load() { documents.getLoader().toString(); }
                @Install(to = "documentsLoader", target = Target.DATA_LOADER)
                private void mismatch() { unbound.getLoader().toString(); }
                """;
        assertThat(screen(directory, xml, code, FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE))
                .containsExactlyInAnyOrder("differentId", "differentTable", "missingTab", "otherRow",
                        "removed", "missingCell", "mismatch");
    }

    @Test
    public void malformedAndOtherModuleDescriptorsCannotRemoveWarnings(@TempDir Path directory) throws IOException {
        Path other = Files.createDirectories(directory.resolve("sibling/src/main/resources/example"));
        Files.writeString(other.resolve("view.xml"), """
                <window xmlns="http://jmix.io/schema/ui/window">
                    <layout><tabSheet id="tabs"><tab id="list"/></tabSheet></layout>
                </window>
                """);
        String code = """
                @Autowired private TabSheet tabs;
                public void read() { tabs.getTab("list").trim(); }
                """;
        assertThat(screen(directory, "<layout>", code, FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE))
                .containsExactly("read");
    }

    @Test
    public void verifiesDeletionAndColumnBeforeReadingOldValues(@TempDir Path directory) throws IOException {
        String code = """
                @EventListener
                public void onChange(EntityChangedEvent<Row> event) {
                    switch (event.getType()) {
                        case CREATED: break;
                        case DELETED: deleted(event); break;
                        default: break;
                    }
                }
                private void deleted(EntityChangedEvent<Row> event) {
                    String name = event.getChanges().getOldValue("name");
                    name.trim();
                }
                @EventListener
                public void onStored(EntityChangedEvent<ExternalRecord> event) {
                    if (enabled() && event.getType().equals(EntityChangedEvent.Type.DELETED)) {
                        external(event);
                    }
                }
                private boolean enabled() { return true; }
                private void external(EntityChangedEvent<ExternalRecord> event) {
                    event.getChanges().getOldValue("code").toString();
                }
                @EventListener
                public void optional(EntityChangedEvent<ExternalRecord> event) {
                    if (event.getType() == EntityChangedEvent.Type.DELETED) {
                        event.getChanges().getOldValue("hint").toString();
                    }
                }
                @EventListener
                public void missing(EntityChangedEvent<Row> event) {
                    if (event.getType() == EntityChangedEvent.Type.DELETED) {
                        event.getChanges().getOldValue("typo").toString();
                    }
                }
                @EventListener
                public void updated(EntityChangedEvent<Row> event) {
                    if (event.getType() == EntityChangedEvent.Type.UPDATED) {
                        event.getChanges().getOldValue("name").toString();
                    }
                }
                @EventListener
                public void shared(EntityChangedEvent<Row> event) {
                    switch (event.getType()) {
                        case UPDATED:
                        case DELETED: event.getChanges().getOldValue("name").toString(); break;
                        default: break;
                    }
                }
                public static class Row {
                    @Column(nullable = false) private String name;
                }
                """;
        assertThat(screen(directory, "", code, FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE))
                .containsExactlyInAnyOrder("optional", "missing", "updated", "shared");
    }
}
