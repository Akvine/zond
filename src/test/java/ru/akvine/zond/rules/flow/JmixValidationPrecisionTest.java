package ru.akvine.zond.rules.flow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class JmixValidationPrecisionTest extends JmixScreenFixture {
    @Test
    public void checksBothComponentIdentityAndValidationExit(@TempDir Path directory) throws IOException {
        String code = """
                @Autowired private ScreenValidation validation;
                private Field<String> name;
                private Field<String> optional;
                public void create() {
                    name = newText();
                    name.setRequired(true);
                    optional = newText();
                }
                private Field<String> newText() { throw new UnsupportedOperationException(); }
                @Subscribe("save")
                public void save() {
                    java.util.List<String> errors = validation.validateUiComponents(java.util.Set.of(name));
                    if (!errors.isEmpty()) { return; }
                    readName(name);
                    readOther(optional);
                    sometimes(name);
                }
                @Subscribe("other")
                public void other() {
                    sometimes(name);
                    java.util.List<String> errors = validation.validateUiComponents(java.util.Set.of(optional));
                    if (!errors.isEmpty()) { return; }
                    readOptional(optional);
                }
                private void readName(Field<String> field) { field.getValue().trim(); }
                private void readOptional(Field<String> field) { field.getValue().trim(); }
                private void readOther(Field<String> field) { field.getValue().trim(); }
                private void sometimes(Field<String> field) { field.getValue().trim(); }
                """;
        assertThat(screen(directory, "", code, FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE))
                .containsExactlyInAnyOrder("readOptional", "readOther", "sometimes");
    }

    @Test
    public void checksChoiceDefaultNullOptionAndClearing(@TempDir Path directory) throws IOException {
        String xml = """
                <layout>
                    <comboBox id="choice" nullOptionVisible="false" required="true"/>
                    <comboBox id="clearable"/>
                    <comboBox id="changed" nullOptionVisible="false" required="true"/>
                    <comboBox id="noDefault" nullOptionVisible="false" required="true"/>
                    <textField id="limit"/>
                    <textField id="other"/>
                </layout>
                """;
        String code = """
                @Autowired private Field<String> choice;
                @Autowired private Field<String> clearable;
                @Autowired private Field<String> changed;
                @Autowired private Field<String> noDefault;
                @Autowired private Field<String> limit;
                @Autowired private Field<String> other;
                @Subscribe
                public void show(BeforeShowEvent event) {
                    choice.setValue("A");
                    clearable.setValue("B");
                    changed.setValue("C");
                    limit.setValue(String.valueOf(0));
                    other.setValue("0");
                }
                @Subscribe("limit")
                public void edit(HasValue.ValueChangeEvent<String> event) {
                    if (event.getValue() == null) { limit.setValue(String.valueOf(0)); }
                }
                public void clear() { changed.setValue(null); }
                @Subscribe("save")
                public void save() {
                    choice.getValue().trim();
                    limit.getValue().trim();
                }
                public void reset() { changed.getValue().trim(); }
                public void empty() { noDefault.getValue().trim(); }
                public void nullable() { clearable.getValue().trim(); }
                public void notNormalized() { other.getValue().trim(); }
                """;
        assertThat(screen(directory, xml, code, FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE))
                .containsExactlyInAnyOrder("reset", "empty", "nullable", "notNormalized");
    }

    @Test
    public void checksTheSourceOfBooleanEvents(@TempDir Path directory) throws IOException {
        String xml = """
                <layout><checkBox id="checked"/><comboBox id="choice"/></layout>
                """;
        String code = """
                @Subscribe("checked")
                public void yes(HasValue.ValueChangeEvent<Boolean> event) {
                    event.getValue().booleanValue();
                }
                @Subscribe("choice")
                public void maybe(HasValue.ValueChangeEvent<Boolean> event) {
                    event.getValue().booleanValue();
                }
                @Subscribe("missing")
                public void absent(HasValue.ValueChangeEvent<Boolean> event) {
                    event.getValue().booleanValue();
                }
                """;
        assertThat(screen(directory, xml, code, FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE))
                .containsExactlyInAnyOrder("maybe", "absent");
    }

    @Test
    public void verifiesThatTheLoaderSuppliesTheFallback(@TempDir Path directory) throws IOException {
        String xml = """
                <data><collection id="items"><loader id="loader"/></collection></data>
                <layout>
                    <entityComboBox id="choice" optionsContainer="items" nullOptionVisible="false" required="true"/>
                </layout>
                """;
        String code = """
                @Autowired private CollectionContainer<String> items;
                @Autowired private Field<String> choice;
                @Autowired private DataManager dataManager;
                private String fallback;
                @Subscribe
                public void show(AfterShowEvent event) { choice.setValue(items.getItems().get(0)); }
                @Install(to = "loader", target = Target.DATA_LOADER)
                private List<String> load() {
                    List<String> list = new java.util.ArrayList<>(defaults());
                    return list;
                }
                private List<String> defaults() {
                    fallback = dataManager.create(String.class);
                    return List.of(fallback);
                }
                @Subscribe("other")
                public void select(HasValue.ValueChangeEvent<String> event) {
                    if (event.getValue() == null) {
                        choice.setValue(fallback);
                    } else {
                        String matching = find(event.getValue());
                        choice.setValue(matching);
                    }
                }
                private String find(String query) {
                    return items.getItems().stream().filter(query::equals).findFirst().orElse(fallback);
                }
                @Subscribe("save")
                public void save() { choice.getValue().trim(); }
                """;
        FlowAnalysis.Kind kind = FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE;
        assertThat(screen(directory, xml, code, kind)).isEmpty();
        String optional = xml.replace(" required=\"true\"", "");
        assertThat(screen(directory, optional, code, kind)).containsExactly("save");
        assertThat(screen(directory, xml, code.replace("orElse(fallback)", "orElse(null)"), kind))
                .containsExactly("save");
        assertThat(screen(directory, xml.replace("id=\"loader\"", "id=\"unrelated\""), code, kind))
                .containsExactly("save");
        String ambiguous = code.replace("find(event.getValue())", "find(missing())")
                + "private String find(Integer other) { return null; }";
        assertThat(screen(directory, xml, ambiguous, kind)).containsExactly("save");
    }

    @Test
    public void requiresARealExitWithIntactValidationResults(@TempDir Path directory) throws IOException {
        String code = """
                @Autowired private ScreenValidation validation;
                private Field<String> field;
                public void create() {
                    field = newText();
                    field.setRequired(true);
                }
                private Field<String> newText() { throw new UnsupportedOperationException(); }
                public void save() {
                    List<String> errors = validation.validateUiComponents(List.of(field));
                    assert errors.isEmpty();
                    read(field);
                    errors.clear();
                    if (!errors.isEmpty()) { return; }
                    afterClear(field);
                }
                private void read(Field<String> source) { source.getValue().trim(); }
                private void afterClear(Field<String> source) { source.getValue().trim(); }
                """;
        assertThat(screen(directory, "", code, FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE))
                .containsExactlyInAnyOrder("read", "afterClear");
    }
}
