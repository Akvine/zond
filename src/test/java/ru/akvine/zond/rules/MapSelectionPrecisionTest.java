package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.NullableDereferenceRule;

import static org.assertj.core.api.Assertions.assertThat;

public class MapSelectionPrecisionTest {
    private static final String SOURCE = """
            import java.util.*;
            class Records {
                private final Map<String, Item> rows = new HashMap<>();
                Map<String, Item> getRows() { return rows; }
                void save(String key, Item item) { this.rows.put(key, item); }
            }
            class Process {
                Records run(Records input) {
                    Records result = new Records();
                    Map<String, String> pending = new HashMap<>();
                    select(input, result, pending);
                    if (!pending.isEmpty()) { finish(input, result, pending); }
                    return result;
                }
                private void select(Records input, Records output, Map<String, String> next) {
                    input.getRows().forEach((key, row) -> {
                        Item item = new Item();
                        row.visit();
                        if (selected()) { next.put(key, "later"); }
                        output.save(key, item);
                    });
                }
                private void finish(Records src, Records dst, Map<String, String> todo) {
                    todo.forEach((id, action) -> {
                        Item first = src.getRows().get(id);
                        Item second = dst.getRows().get(id);
                        first.visit();
                        second.visit();
                    });
                }
            }
            """;

    @Test
    public void verifiesBothTheOriginalAndCorrespondingOutputValues() {
        assertThat(RuleTests.check(new NullableDereferenceRule(), SOURCE)).isEmpty();
        assertThat(RuleTests.lines(new NullableDereferenceRule(), SOURCE.replace("row.visit();", "")))
                .containsExactly(27);
        for (String changed : new String[] {
                SOURCE.replace("output.save(key, item)", "output.save(key.trim(), item)"),
                SOURCE.replace("output.save(key, item)", "output.save(key, null)"),
                SOURCE.replace("output.save(key, item)", "if (selected()) { output.save(key, item); }"),
                SOURCE.replace("rows.put(key, item)", "rows.put(key, null)"),
                SOURCE.replace("dst.getRows().get(id)", "dst.getRows().get(action)")
        }) {
            assertThat(RuleTests.lines(new NullableDereferenceRule(), changed)).as(changed).containsExactly(28);
        }
    }

    @Test
    public void rejectsInterveningWritesAdditionalEntryPointsAndUnrelatedKeys() {
        for (String changed : new String[] {
                SOURCE.replace("next.put(key,", "next.put(key.toUpperCase(),"),
                SOURCE.replace("select(input, result, pending);", "select(input, result, pending); pending.put(id, id);"),
                SOURCE.replace("next.put(key,", "next.put(other, other); next.put(key,"),
                SOURCE.replace("output.save(key, item);", "if (skip()) { return; } output.save(key, item);"),
                SOURCE.replace("private void finish", "public void finish"),
                SOURCE.replace("return result;", "finish(input, result, pending); return result;"),
                SOURCE.replace("row.visit();", "row.visit(); input.getRows().clear();"),
                SOURCE.replace("row.visit();", "row.visit(); unknown(input);"),
                SOURCE.replace("row.visit();", "row.visit(); mutate(input);")
                        .replace("class Process {", "class Process { private void mutate(Records r) { r.getRows().clear(); }")
        }) {
            assertThat(RuleTests.lines(new NullableDereferenceRule(), changed)).as(changed).containsExactly(27, 28);
        }
    }
}
