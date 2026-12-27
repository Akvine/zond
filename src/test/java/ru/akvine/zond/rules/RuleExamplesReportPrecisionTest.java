package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.examples.RuleExample;
import ru.akvine.zond.rules.logical.TransactionOnPrivateMethodRule;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class RuleExamplesReportPrecisionTest {
    @Test
    public void treatsFilePathsAndSourceCodeAsText() throws IOException {
        RuleExample example = RuleExample.file(1, "a<b&c>.java", "</code><script>unexpected()</script>", "{{count}}");
        String html = RuleExamplesReport.render(List.of(new TransactionOnPrivateMethodRule()), List.of(example));
        assertThat(html).contains("<details id=\"jr-1\">", "a&lt;b&amp;c&gt;.java",
                        "&lt;/code&gt;&lt;script&gt;unexpected()&lt;/script&gt;", "<code>{{count}}</code>")
                .doesNotContain("<script>unexpected()</script>", "{{rules}}");
    }

    @Test
    public void refusesToPublishAnIncompleteOrAmbiguousCatalog() {
        List<Rule> rules = List.of(new TransactionOnPrivateMethodRule());
        RuleExample pair = RuleExample.pair(1, "A", "B");
        assertThatThrownBy(() -> RuleExamplesReport.render(rules, List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("jr:1");
        assertThatThrownBy(() -> RuleExamplesReport.render(rules, List.of(pair, pair)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("jr:1");
        assertThatThrownBy(() -> RuleExamplesReport.render(List.of(), List.of(pair)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("jr:1");
    }
}
