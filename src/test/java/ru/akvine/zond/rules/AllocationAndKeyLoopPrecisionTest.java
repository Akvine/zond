package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.performance.KeySetWithGetRule;
import ru.akvine.zond.rules.performance.MapperPerCallRule;

import static org.assertj.core.api.Assertions.assertThat;

public class AllocationAndKeyLoopPrecisionTest {
    @Test
    public void distinguishesStartupWorkFromPerElementPerScopeAndExplicitCalls() {
        String source = """
                @Component class Registry {
                    @PostConstruct public void start() {
                        ObjectMapper mapper = new ObjectMapper();
                        for (String file : files) { use(new ObjectMapper()); }
                        pool.submit(() -> use(new ObjectMapper()));
                    }
                    static String encode(Object data) { return new ObjectMapper().writeValueAsString(data); }
                }
                """;
        assertThat(RuleTests.lines(new MapperPerCallRule(), source)).containsExactly(4, 5, 7);
        assertThat(RuleTests.lines(new MapperPerCallRule(), source.replace("@Component", "@Component @Scope(\"prototype\")")))
                .containsExactly(3, 4, 5, 7);
        assertThat(RuleTests.lines(new MapperPerCallRule(), source.replace("static String", "void again() { start(); } static String")))
                .containsExactly(3, 4, 5, 7);
    }

    @Test
    public void differentiatesAFullScanForOneKeyFromRepeatedMapAccess() {
        String source = """
                class Columns {
                    void read(Map<String, Object> row, Map<String, Object> other, String column) {
                        for (String key : row.keySet()) {
                            if (!key.equals(column)) { continue; }
                            use(row.get(key));
                        }
                        for (String key : row.keySet()) { use(row.get(key)); }
                        for (String key : row.keySet()) { use(other.get(key)); }
                        for (String key : row.keySet()) { key = column; use(row.get(key)); }
                    }
                }
                """;
        assertThat(RuleTests.check(new KeySetWithGetRule(), source)).hasSize(2).satisfiesExactly(
                first -> assertThat(first.message()).contains("одного ключа", "column").doesNotContain("entrySet"),
                second -> assertThat(second.message()).contains("entrySet"));
    }
}
