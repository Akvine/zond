package ru.akvine.zond.services;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.cli.SessionSettings;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.logical.TransactionOnPrivateMethodRule;
import ru.akvine.zond.rules.performance.FileBytesInResponseRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class RulePlanTest {
    @Test
    public void honorsConfiguredSeverityAndKeepsSelectionIndependentOfTheCatalog() {
        Rule critical = new TransactionOnPrivateMethodRule();
        Rule sql = new SqlDestructiveStatementRule();
        Rule bytes = new FileBytesInResponseRule();
        List<Rule> catalog = new ArrayList<>(List.of(bytes, sql, critical));
        ScanOptions options = SessionSettings.of(null, "", "CRITICAL", false).toScanOptions();
        RulePlan plan = RulePlan.select(catalog, RuleSettings.of(Map.of("jr-290.level", "CRITICAL")), options);
        assertThat(catalog).containsExactly(bytes, sql, critical);
        catalog.clear();
        assertThat(plan.active()).containsExactly(critical, sql);
        assertThat(plan.disabled()).isOne();
        assertThatThrownBy(() -> plan.active().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    public void neverExecutesInactiveRulesEvenIfExplicitlySelected() {
        Rule inactive = new TransactionOnPrivateMethodRule() {
            @Override
            public boolean enabled() {
                return false;
            }
        };
        RulePlan plan = RulePlan.select(List.of(inactive, new SqlDestructiveStatementRule()),
                RuleSettings.empty(), ScanOptions.defaults().withOnlyRules("jr:1"));
        assertThat(plan.active()).isEmpty();
        // В отчёте считаются только правила, отключённые пользователем.
        assertThat(plan.disabled()).isOne();
    }
}
