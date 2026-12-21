package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.EqualsOnPossibleNullRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class StringValueContextPrecisionTest {
    private final EqualsOnPossibleNullRule rule = new EqualsOnPossibleNullRule();

    @Test
    public void contextIncludesEveryPrivateCallerAndLaterAssignments() {
        String code = """
                class Views {
                    private boolean matches(String property) { return property.equals("owner"); }
                    void init() {
                        matches("name");
                        matches("owner");
                    }
                    private boolean other(String property) {
                        property = maybe();
                        return property.equals("owner");
                    }
                    void testOther() { other("name"); }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(9);
        assertThat(RuleTests.lines(rule, code.replace("matches(\"name\")", "matches(null)"))).containsExactly(2, 9);
        assertThat(RuleTests.lines(rule, code.replace("private boolean matches", "public boolean matches")))
                .containsExactly(2, 9);
    }

    @Test
    public void earlierDereferenceMustBeEvaluatedAndGuardsMustApplyToTheSameValue() {
        assertThat(RuleTests.lines(rule, """
                class Checks {
                    boolean invalid(String status) {
                        return status == null && status.equals("yes");
                    }
                    boolean guarded(String status) {
                        return status == null || status.equals("yes");
                    }
                    boolean changed(String status) {
                        if (status == null) { return false; }
                        status = getValue();
                        return status.equals("yes");
                    }
                    boolean separateBranch(boolean flag, String status) {
                        if (flag) status.trim();
                        return status.equals("yes");
                    }
                }
                """)).containsExactly(3, 11, 15);
    }

    @Test
    public void jmixChangeEventsButNotArbitraryObjectsWithPropertyGetters() {
        String code = """
                import io.jmix.ui.model.InstanceContainer;
                class Handler {
                    @Subscribe void onChange(InstanceContainer.ItemPropertyChangeEvent<Item> event) {
                        check(event.getProperty().equals("name"));
                        check(event.getValue().equals("name"));
                    }
                    void start(InstanceContainer<Item> holder) {
                        holder.addItemPropertyChangeListener(change -> check(change.getProperty().equals("type")));
                    }
                    void manual(Other event) { check(event.getProperty().equals("code")); }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(5, 10);
        assertThat(RuleTests.lines(rule, code.replace("io.jmix.ui.model", "example")))
                .containsExactly(4, 5, 8, 10);
    }

    @Test
    public void knownWriteSitesAreEvidenceButExternalDataCanStillBeNull() {
        String model = """
                @Data @AllArgsConstructor class Element { private int x; private String tag; }
                """;
        String code = """
                class Grid {
                    Element create() { return new Element(1, "unknown"); }
                    protected boolean selected(Element value) { return value.getTag().equals("x"); }
                    void change(Element value) { value.setTag(label()); }
                    private String label() { int id = 4; String text = String.valueOf(id); return text; }
                }
                """;
        List<Violation> findings = RuleTests.checkProject(rule, Map.of("Element.java", model, "Grid.java", code));
        assertThat(findings).singleElement().extracting(Violation::confidence).isEqualTo(Confidence.SUSPICION);
        assertThat(RuleTests.checkProject(rule, Map.of("Element.java", model,
                "Grid.java", code.replace("setTag(label())", "setTag(null)"))))
                .singleElement().extracting(Violation::confidence).isNotEqualTo(Confidence.SUSPICION);
    }
}
