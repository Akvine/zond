package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.flow.FlowAnalysis;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class CollectionFlowPrecisionTest {
    @Test
    public void preservesZeroIterationsAndBreaksWhenNeeded() {
        String source = """
                import java.util.Map;
                import java.util.List;
                import org.springframework.util.CollectionUtils;
                class Usage {
                    public void known(Map<String, String> values, @Nullable String message) {
                        if (CollectionUtils.isEmpty(values)) { return; }
                        for (Map.Entry<String, String> item : values.entrySet()) {
                            message = message.replace(item.getKey(), item.getValue());
                        }
                        message.trim();
                    }
                    public void plain(List<String> list, @Nullable String message) {
                        if (list.isEmpty()) { return; }
                        for (String item : list) { message = "ok"; }
                        message.trim();
                    }
                    public void maybe(Map<String, String> values, @Nullable String message) {
                        for (String key : values.keySet()) { message = "ok"; }
                        message.trim();
                    }
                    public void stopped(Map<String, String> values, @Nullable String message, boolean done) {
                        if (values.isEmpty()) { return; }
                        for (String value : values.values()) {
                            if (done) { break; }
                            message = "ok";
                        }
                        message.trim();
                    }
                    public void cleared(List<String> list, @Nullable String message) {
                        if (list.isEmpty()) { return; }
                        list.clear();
                        for (String item : list) { message = "ok"; }
                        message.trim();
                    }
                }
                """;
        assertThat(warnings(source)).containsExactlyInAnyOrder("known", "maybe", "stopped", "cleared");
    }

    @Test
    public void treatsOnlyStandardCollectorsWithoutACustomSupplierAsTotal() {
        String source = """
                import java.util.List;
                import java.util.Map;
                import java.util.stream.Collectors;
                class Usage {
                    @Nullable private Map<String, Integer> index(List<String> items) {
                        return items.stream().collect(Collectors.toMap(String::trim, String::length));
                    }
                    @Nullable private List<String> sometimes(List<String> items) {
                        if (items == null) { return null; }
                        return items.stream().collect(Collectors.toList());
                    }
                    @Nullable private Map<String, Integer> custom(List<String> items) {
                        return items.stream().collect(Collectors.toMap(String::trim, String::length, Integer::sum, () -> null));
                    }
                    @Nullable public List<String> open(List<String> items) {
                        return items.stream().collect(Collectors.toList());
                    }
                    public void useIndex(List<String> items) { index(items).size(); }
                    public void partial(List<String> items) { sometimes(items).size(); }
                    public void customFactory(List<String> items) { custom(items).size(); }
                    public void overridable(List<String> items) { open(items).size(); }
                }
                """;
        assertThat(warnings(source)).containsExactlyInAnyOrder("partial", "customFactory", "overridable");
    }

    private List<String> warnings(String source) {
        return FlowAnalysis.of(RuleTests.project(Map.of("Usage.java", source)))
                .findings(Set.of(FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE)).stream()
                .map(issue -> issue.finding().node().findAncestor(MethodDeclaration.class).orElseThrow().getNameAsString())
                .toList();
    }
}
