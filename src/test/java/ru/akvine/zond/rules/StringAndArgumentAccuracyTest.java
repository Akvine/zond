package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.exceptions.ExplicitNullPointerExceptionRule;
import ru.akvine.zond.rules.logical.NullCheckAfterNormalizationRule;
import ru.akvine.zond.rules.performance.SingleCharacterSearchRule;

import static org.assertj.core.api.Assertions.assertThat;

public class StringAndArgumentAccuracyTest {
    @Test
    public void explainsAnEmptyNullCheckWithoutChangingItsContract() {
        assertThat(RuleTests.lines(new ExplicitNullPointerExceptionRule(), """
                class Client {
                    public void configure(String name, String id) {
                        if (name == null) {
                            throw new NullPointerException();
                        }
                        if (null == id) { throw new java.lang.NullPointerException(" "); }
                    }
                }
                """)).containsExactly(4, 6);
    }

    @Test
    public void leavesExplainedErrorsAndOtherControlPathsAlone() {
        assertThat(RuleTests.lines(new ExplicitNullPointerExceptionRule(), """
                class Client {
                    private String internal;
                    public void configure(String name) {
                        if (name == null) { throw new NullPointerException("name"); }
                        if (internal == null) { throw new NullPointerException(); }
                        if (name.isBlank()) { throw new NullPointerException(); }
                        if (null == name) { throw failure(); }
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void skipsApplicationExceptionWithTheSameName() {
        assertThat(RuleTests.lines(new ExplicitNullPointerExceptionRule(), """
                import local.NullPointerException;
                class Client {
                    public void configure(String id) {
                        if (id == null) { throw new NullPointerException(); }
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void recognizesStringSearchWithOffsetAndEscapes() {
        assertThat(RuleTests.lines(new SingleCharacterSearchRule(), """
                class Resources {
                    public void extract(String path) {
                        int start = path.indexOf("!");
                        int stop = path.lastIndexOf("/", start);
                        int next = "a".indexOf("\\n");
                    }
                }
                """)).containsExactly(3, 4, 5);
    }

    @Test
    public void skipsOtherOverloadsAndSupplementaryCharacters() {
        assertThat(RuleTests.lines(new SingleCharacterSearchRule(), """
                import java.util.List;
                class Search {
                    public void find(String text, StringBuilder builder, List<String> list) {
                        list.indexOf("a");
                        text.indexOf('a');
                        text.indexOf("ab");
                        text.indexOf("");
                        text.lastIndexOf("🍵");
                        builder.indexOf("a");
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void ignoresUserDefinedStringClass() {
        assertThat(RuleTests.lines(new SingleCharacterSearchRule(), """
                import model.String;
                class Search {
                    public int find(String key) { return key.indexOf("a"); }
                }
                """)).isEmpty();
    }

    @Test
    public void checksTheLookupBeforeNormalizingAString() {
        assertThat(RuleTests.lines(new NullCheckAfterNormalizationRule(), """
                import java.util.HashMap;
                class Options {
                    private HashMap<String, String> options;
                    public boolean enabled(String key) {
                        String normalized = this.options.get(key).toUpperCase(java.util.Locale.ROOT);
                        if (null == normalized) { return false; }
                        return "YES".equals(normalized);
                    }
                }
                """)).containsExactly(5);
    }

    @Test
    public void skipsReassignedValuesAndChecksOfOriginalLookup() {
        assertThat(RuleTests.lines(new NullCheckAfterNormalizationRule(), """
                import java.util.Map;
                class Options {
                    public String get(Map<String, String> options, String key) {
                        String text = options.get(key);
                        if (text == null) { return ""; }
                        String normalized = options.get(key).trim();
                        normalized = transform(normalized);
                        if (normalized != null) { return normalized; }
                        return text;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void skipsUnverifiedContainerAndResultTypes() {
        assertThat(RuleTests.lines(new NullCheckAfterNormalizationRule(), """
                import demo.Map;
                class Search {
                    public String find(Map<String, String> options) {
                        String value = options.get("key").trim();
                        if (value == null) { return ""; }
                        return value;
                    }
                }
                """)).isEmpty();
    }
}
