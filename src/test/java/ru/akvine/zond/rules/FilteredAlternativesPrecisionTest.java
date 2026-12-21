package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class FilteredAlternativesPrecisionTest {
    private static final String PROGRAM = """
            import java.util.List;
            import java.util.stream.Collectors;
            @Data class Row { private Value value; }
            @Data class Value { private long start; private long end; private boolean used; }
            class Usage {
                public void use(List<Row> rows, long key) {
                    List<Row> matches = rows.stream().filter(r -> {
                        if (!r.getValue().isUsed()) {
                            return r.getValue().getStart() == key || r.getValue().getEnd() == key;
                        }
                        return false;
                    }).sorted((a,b) -> {
                        if (a.getValue().getStart() == key) { return -1; }
                        return 1;
                    }).collect(Collectors.toList());
                    if (!matches.isEmpty()) {
                        Row selected = matches.get(0);
                        Object result = null;
                        if (selected.getValue().getStart() == key) {
                            result = new Object();
                        } else if (selected.getValue().getEnd() == key) {
                            result = new Object();
                        }
                        result.hashCode();
                    }
                }
            }
            """;

    @Test
    public void followsFilterThroughSortingAndATerminalOperation() {
        assertThat(warnings(PROGRAM)).isEmpty();
        assertThat(warnings(PROGRAM.replace(".collect(Collectors.toList())", ".toList()"))).isEmpty();
    }

    @Test
    public void rejectsMutatingOrIncompletePredicates() {
        for (String invalid : List.of(
                PROGRAM.replace("selected.getValue().getStart() == key", "selected.getValue().getStart() != key"),
                PROGRAM.replace("return false;", "return true;"),
                PROGRAM.replace("Object result", "selected.getValue().setEnd(0L); Object result"),
                PROGRAM.replace(".sorted(", ".map(item -> new Row()).sorted("),
                PROGRAM.replace("return 1;", "b.getValue().setStart(1L); return 1;"),
                PROGRAM.replace("!matches.isEmpty()", "matches.add(new Row())"),
                PROGRAM.replace("private long end;", "private long end; public long getEnd() { return end++; }"),
                PROGRAM.replace("Object result", "key++; Object result")
        )) {
            assertThat(warnings(invalid)).as(invalid).hasSize(1);
        }
    }

    @Test
    public void allowsOnlyIndependentGeneratedSetters() {
        String program = PROGRAM.replace("Object result", "selected.getValue().setUsed(true); Object result");
        assertThat(warnings(program)).isEmpty();
        assertThat(warnings(program.replace("private boolean used;",
                "private boolean used; public void setUsed(boolean value) { this.end = 0L; }"))).hasSize(1);
    }

    private List<Violation> warnings(String source) {
        return new PossibleNullDereferenceRule().checkProject(RuleTests.project(Map.of("Usage.java", source)));
    }
}
