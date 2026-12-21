package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.rules.logical.CastWithoutInstanceofRule;

import static org.assertj.core.api.Assertions.assertThat;

public class CastOriginPrecisionTest {
    @Test
    public void verifiesEveryProjectImplementationOfAnInternalMarker() {
        String source = """
                class Queue {
                    interface Marker {}
                    static class Node {}
                    static final class First extends Node implements Marker {}
                    static final class Second extends Node implements Marker {}
                    Object resolve(Object e) {
                        if (e instanceof Marker) { return (Node) e; }
                        return null;
                    }
                }
                """;
        assertThat(RuleTests.check(new CastWithoutInstanceofRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source.replace("Object resolve",
                "static final class Other implements Marker {} Object resolve"))).containsExactly(7);
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source.replace("interface Marker", "public interface Marker")))
                .containsExactly(7);
    }

    @Test
    public void aHomogeneousContextIsWeakerEvidenceThanAnExplicitTypeTest() {
        String source = """
                import io.jmix.core.*;
                class Editor {
                    DataManager manager;
                    void save(Invoice invoice, Receipt other) {
                        SaveContext pending = new SaveContext();
                        pending.saving(invoice);
                        manager.save(pending);
                        pending.getEntitiesToSave().stream().map((Object o) -> (Invoice) o);
                    }
                }
                """;
        assertThat(RuleTests.check(new CastWithoutInstanceofRule(), source)).singleElement().satisfies(item -> {
            assertThat(item.errorLevel()).isEqualTo(ErrorLevel.INFO);
            assertThat(item.message()).contains("SaveContext");
        });
        for (String change : new String[] {"pending.saving(other);", "addMore(pending);", "pending.getEntitiesToSave().add(other);"}) {
            assertThat(RuleTests.check(new CastWithoutInstanceofRule(), source.replace("manager.save", change + " manager.save")))
                    .singleElement().satisfies(item -> assertThat(item.errorLevel()).isEqualTo(ErrorLevel.MINOR));
        }
    }

    @Test
    public void aDateFieldSelectedByTheUiStillRequiresTheComponentToMatch() {
        String source = """
                import java.util.Date;
                import io.jmix.ui.component.Field;
                @UiController class Fields {
                    Object convert(Field field, Kind type) {
                        Object value = field.getValue();
                        switch (type) {
                            case OTHER: value = null; break;
                            case TIMESTAMP:
                                if (value != null) { value = new Timestamp(((Date) value).getTime()); }
                                break;
                        }
                        return value;
                    }
                }
                """;
        assertThat(RuleTests.check(new CastWithoutInstanceofRule(), source)).singleElement().satisfies(item -> {
            assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(item.message()).contains("TIMESTAMP", "java.util.Date");
        });
        assertThat(RuleTests.check(new CastWithoutInstanceofRule(), source.replace("case TIMESTAMP", "case STRING")))
                .singleElement().satisfies(item -> assertThat(item.errorLevel()).isEqualTo(ErrorLevel.MINOR));
    }

    @Test
    public void nullOrAnInstanceCanBeCastEvenIfTheConditionUsesALocalFlag() {
        String source = """
                class Ordering {
                    void compare(Object value, Object other) {
                        boolean comparable = value == null || value instanceof Comparable;
                        if (comparable) { compare((Comparable) value, (Comparable) other); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source)).containsExactly(4);
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source.replace("value == null", "value != null")))
                .containsExactly(4, 4);
    }

    @Test
    public void verifiesTheTargetBranchAndReassignment() {
        String source = """
                class Service {
                    void run(Object x, Object y, boolean flag) {
                        if (x instanceof String) { use((String) x); }
                        if (x instanceof String) { use((Integer) x); }
                        if (!(x instanceof String)) { use((String) x); }
                        if (x instanceof String || flag) { use((String) x); }
                        if (x.getClass() == String.class) { use((String) y); }
                        if (Integer.class.isInstance(x)) { use((Integer) x); }
                        if (x instanceof String) { x = y; use((String) x); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source)).containsExactly(4, 5, 6, 7, 9);
    }

    @Test
    public void retainsTypeTestsOnlyThroughElementPreservingStages() {
        String source = """
                class Conversions {
                    void check(List<Object> values, boolean flag) {
                        values.stream().filter(String.class::isInstance).map(x -> (String) x);
                        values.stream().filter(o -> o instanceof String).distinct().peek(v -> use((String) v));
                        values.stream().filter(Integer.class::isInstance).map(x -> (String) x);
                        values.stream().filter(o -> !(o instanceof String)).map(x -> (String) x);
                        values.stream().filter(o -> o instanceof String || flag).map(x -> (String) x);
                        values.stream().filter(o -> o != null).map(x -> (String) x);
                    }
                }
                """;
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source)).containsExactly(5, 6, 7, 8);
    }

    @Test
    public void tracesAnOverloadedThrowingTypePrecondition() {
        String source = """
                class Store {
                    protected void validate(Class<?> type) {
                        if (!Record.class.isAssignableFrom(type)) { throw new IllegalArgumentException(); }
                    }
                    protected void validate(Object o) { validate(o.getClass()); }
                    void write(List<Object> values) {
                        for (Object value : values) {
                            validate(value);
                            Record entry = (Record) value;
                        }
                    }
                }
                """;
        assertThat(RuleTests.check(new CastWithoutInstanceofRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source.replace("!Record", "Record"))).containsExactly(9);
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source.replace("!Record", "!Other"))).containsExactly(9);
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source.replace("throw new IllegalArgumentException()", "return")))
                .containsExactly(9);
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source
                + "class Other extends Store { protected void validate(Object ignored) {} }")).containsExactly(9);
    }

    @Test
    public void separatesEnumConstantsFromArbitraryOrOverwrittenObjects() {
        String source = """
                class Binder {
                    void values(Class<?> type, Object[] input) {
                        Object[] constants = type.getEnumConstants();
                        for (Object value : constants) { String name = ((Enum<?>) value).name(); }
                    }
                }
                """;
        assertThat(RuleTests.check(new CastWithoutInstanceofRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source.replace("type.getEnumConstants()", "input")))
                .containsExactly(4);
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), source.replace("for (", "constants[0] = input[0]; for (")))
                .containsExactly(4);
    }
}
