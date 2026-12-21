package ru.akvine.zond.rules.flow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE;

public class JmixBindingPrecisionTest extends JmixScreenFixture {
    @Test
    public void checksBothArgumentsOnEachPath(@TempDir Path directory) throws IOException {
        String xml = """
                <layout><entityComboBox id="first"/><entityComboBox id="second"/></layout>
                """;
        String code = """
                @Autowired private Field<String> first;
                @Autowired private Field<String> second;
                private void read(HasValue<String> current, String key) {
                    if (current.getValue() == null) { return; }
                    if (key.equals("first")) { first.getValue().trim(); }
                }
                public void save(String dynamic) {
                    read(first, "first");
                    read(second, "second");
                }
                """;
        assertThat(screen(directory, xml, code, POSSIBLE_NULL_DEREFERENCE)).isEmpty();
        for (String value : new String[] {"dynamic", "\"first\""}) {
            String alternative = code.replace("read(second, \"second\")", "read(second, " + value + ")");
            assertThat(screen(directory, xml, alternative, POSSIBLE_NULL_DEREFERENCE)).containsExactly("read");
        }
        String reassigned = code.replace("if (key", "key = \"first\"; if (key");
        assertThat(screen(directory, xml, reassigned, POSSIBLE_NULL_DEREFERENCE)).containsExactly("read");
        String changed = code.replace("if (key", "current.setValue(null); if (key");
        assertThat(screen(directory, xml, changed, POSSIBLE_NULL_DEREFERENCE)).containsExactly("read");
    }

    @Test
    public void linksAFormToTheCurrentEntityOnlyUntilItChanges(@TempDir Path directory) throws IOException {
        String xml = """
                <data><instance id="row"/></data>
                <layout>
                    <form id="form" dataContainer="row">
                        <column>
                            <comboBox id="title" property="title"/>
                            <comboBox id="other" property="other"/>
                            <comboBox id="separate" dataContainer="otherRow" property="title"/>
                        </column>
                    </form>
                </layout>
                """;
        String controller = "@EditedEntityContainer(\"row\") public class Controller extends StandardEditor<Controller.Row>";
        String code = """
                public interface Row { String getTitle(); }
                @Autowired private Field<String> title;
                @Autowired private Field<String> other;
                @Autowired private Field<String> separate;
                public void submit(boolean urgent) {
                    boolean ready = !getEditedEntity().getTitle().isBlank() || urgent;
                    if (ready) { valid(); wrong(); }
                }
                private void valid() { title.getValue().trim(); }
                private void wrong() { other.getValue().trim(); separate.getValue().trim(); }
                """;
        assertThat(screen(directory, xml, controller, code, POSSIBLE_NULL_DEREFERENCE))
                .containsExactly("wrong", "wrong");
        for (String invalid : new String[] {
                code.replace("ready = !", "ready = urgent || !"),
                code.replace("if (ready)", "title.setValue(null); if (ready)"),
                code + "public void bypass() { valid(); }"
        }) {
            assertThat(screen(directory, xml, controller, invalid, POSSIBLE_NULL_DEREFERENCE))
                    .containsExactlyInAnyOrder("valid", "wrong", "wrong");
        }
    }
}
