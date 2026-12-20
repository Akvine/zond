package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;

import static org.assertj.core.api.Assertions.assertThat;

public class NullableResultGuardPrecisionTest {
    @Test
    public void hasSomethingDoesNotMakeEveryNullableMethodNonNull() {
        String body = """
                class Reader {
                    List<String> tokens;
                    int index;
                    public boolean hasNext() { return index < tokens.size(); }
                    public boolean hasPermission() { return enabled; }
                    @Nullable public String peek() { return index < tokens.size() ? tokens.get(index) : null; }
                    @Nullable public String lookup() { return null; }
                    public void advance() { index++; }
                }
                class Client {
                    public void run(Reader reader, boolean override) {
                        if (reader.hasNext()) { reader.peek().trim(); }
                        if (reader.hasPermission()) { reader.peek().trim(); }
                        if (reader.hasNext()) { reader.lookup().trim(); }
                        if (!reader.hasNext()) { reader.peek().trim(); }
                        if (reader.hasNext() || override) { reader.peek().trim(); }
                        if (reader.hasNext()) { reader.advance(); reader.peek().trim(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new PossibleNullDereferenceRule(), body)).containsExactly(13, 14, 15, 16, 17);
    }

    @Test
    public void loopLimitOnlyDischargesTheMatchingNullExit() {
        String body = """
                class Rows {
                    private String[] values;
                    private String[] extras;
                    public int size() { return values.length; }
                    @Nullable public String value(int i) { return i < values.length ? values[i] : null; }
                    @Nullable public String extra(int i) { return i < extras.length ? extras[i] : null; }
                    @Nullable public String missing(int i) { return null; }
                }
                class Client {
                    public void read(Rows rows) {
                        for (int i = 0; i < rows.size(); i++) { rows.value(i).trim(); }
                        for (int i = 0; i < rows.size(); i++) { rows.extra(i).trim(); }
                        for (int i = 0; i < rows.size(); i++) { rows.missing(i).trim(); }
                        for (int i = 0; i < rows.size(); i++) { i++; rows.value(i).trim(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new PossibleNullDereferenceRule(), body)).containsExactly(12, 13, 14);
    }
}
