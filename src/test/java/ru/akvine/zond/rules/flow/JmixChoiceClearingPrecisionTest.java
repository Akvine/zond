package ru.akvine.zond.rules.flow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE;

public class JmixChoiceClearingPrecisionTest extends JmixScreenFixture {
    private static final String SCREEN = """
            @Autowired private Field<String> selected;
            @Subscribe
            public void show(AfterShowEvent event) {
                selected.setValue("A");
            }
            @Subscribe("save")
            public void save() {
                String value = selected.getValue();
                value.trim();
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"comboBox", "entityComboBox"})
    public void hidingTheEmptyChoiceDoesNotDisableTheClearShortcut(String type, @TempDir Path directory)
            throws IOException {
        String xml = "<layout><" + type + " id=\"selected\" nullOptionVisible=\"false\"/></layout>";
        assertThat(screen(directory, xml, SCREEN, POSSIBLE_NULL_DEREFERENCE)).containsExactly("save");
        String guard = SCREEN.replace("value.trim();", "if (value != null) { value.trim(); }");
        assertThat(screen(directory, xml, guard, POSSIBLE_NULL_DEREFERENCE)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"required=\"true\"", "enabled=\"false\"", "editable=\"false\""})
    public void retainsInitializedValuesOnlyWhileTheConstraintHolds(String setting, @TempDir Path directory)
            throws IOException {
        String xml = "<layout><entityComboBox id=\"selected\" nullOptionVisible=\"false\" " + setting + "/></layout>";
        assertThat(screen(directory, xml, SCREEN, POSSIBLE_NULL_DEREFERENCE)).isEmpty();
        String method = switch (setting) {
            case "required=\"true\"" -> "setRequired(false)";
            case "enabled=\"false\"" -> "setEnabled(true)";
            default -> "setEditable(true)";
        };
        String changed = SCREEN + "public void edit() { selected." + method + "; }";
        assertThat(screen(directory, xml, changed, POSSIBLE_NULL_DEREFERENCE)).containsExactly("save");
    }

    @Test
    public void explicitClearsAndCustomWidgetsInvalidateTheDefault(@TempDir Path directory) throws IOException {
        String xml = """
                <layout><comboBox id="selected" required="true" nullOptionVisible="false"/></layout>
                """;
        String code = SCREEN + "public void reset() { selected.setValue(null); }";
        assertThat(screen(directory, xml, code, POSSIBLE_NULL_DEREFERENCE)).containsExactly("save");
        String custom = xml.replace("<comboBox", "<comboBox class=\"custom.Choice\"");
        assertThat(screen(directory, custom, SCREEN, POSSIBLE_NULL_DEREFERENCE)).containsExactly("save");
    }

    @Test
    public void checksTheChangeEventIndependentlyOfTheInitialValue(@TempDir Path directory) throws IOException {
        String xml = """
                <layout><entityComboBox id="selected" nullOptionVisible="false"/></layout>
                """;
        String code = """
                @Autowired private Field<String> selected;
                @Subscribe
                public void show(BeforeShowEvent event) {
                    selected.addValueChangeListener(change -> {
                        change.getValue().trim();
                    });
                    selected.setValue("A");
                }
                """;
        assertThat(screen(directory, xml, code, POSSIBLE_NULL_DEREFERENCE)).containsExactly("show");
        String guarded = code.replace("change.getValue().trim();",
                "String value = change.getValue(); if (value != null) { value.trim(); }");
        assertThat(screen(directory, xml, guarded, POSSIBLE_NULL_DEREFERENCE)).isEmpty();
    }
}
