package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.InternalCollectionExposureRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ExposedFieldsPrecisionTest {
    @Test
    public void onlyKnownReadOnlyFactoriesQualifyAndMutableReassignmentMatters() {
        String code = """
                class Factory {
                    public static List<String> of() { return new ArrayList<>(); }
                    public List<String> toList() { return new ArrayList<>(); }
                }
                class State {
                    private List<String> a = List.of();
                    private List<String> b = Factory.of();
                    private List<String> c = new Factory().toList();
                    private List<String> d = Collections.emptyList();
                    private List<String> fixed = List.copyOf(other);
                    public void reset() { a = new ArrayList<>(); }
                    public List<String> first() { return a; }
                    public List<String> second() { return b; }
                    public List<String> third() { return c; }
                    public List<String> empty() { return d; }
                    public List<String> safe() { return fixed; }
                }
                """;
        assertThat(RuleTests.lines(new InternalCollectionExposureRule(), code)).containsExactly(12, 13, 14);
    }

    @Test
    public void protectedTestOverrideWhoseCallerCopiesItsResult() {
        String base = """
                abstract class Builder {
                    protected abstract Map<String, String> load();
                    public Map<String, String> build() { return new HashMap<>(load()); }
                }
                """;
        String fixture = """
                class BuilderTest {
                    @Test public void run() { new Local().build(); }
                    private class Local extends Builder {
                        private final Map<String, String> items = new HashMap<>();
                        @Override protected Map<String, String> load() { return items; }
                    }
                }
                """;
        String file = "src/test/java/BuilderTest.java";
        InternalCollectionExposureRule rule = new InternalCollectionExposureRule();
        assertThat(RuleTests.checkProject(rule, Map.of("Builder.java", base, file, fixture))).isEmpty();
        String leaking = base.replace("new HashMap<>(load())", "load()");
        assertThat(RuleTests.checkProject(rule, Map.of("Builder.java", leaking, file, fixture))).hasSize(1);
    }

    @Test
    public void adviceMatchesDateAndArrayDepth() {
        String code = """
                class State {
                    private byte[] bytes;
                    private Date date;
                    private Boolean[][] rows;
                    public byte[] bytes() { return bytes; }
                    public Date date() { return date; }
                    public Boolean[][] rows() { return rows; }
                }
                """;
        List<Violation> findings = RuleTests.check(new InternalCollectionExposureRule(), code);
        assertThat(findings.get(0).message()).contains("clone()");
        assertThat(findings.get(1).message()).contains("даты");
        assertThat(findings.get(2).message()).contains("вложенные");
    }
}
