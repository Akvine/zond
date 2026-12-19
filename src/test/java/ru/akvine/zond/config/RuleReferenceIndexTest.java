package ru.akvine.zond.config;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.RuleInfo;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.rules.codesmell.LongMethodRule;
import ru.akvine.zond.rules.codesmell.TooManyParametersRule;
import ru.akvine.zond.services.RuleCatalog;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RuleReferenceIndexTest {
    private static final RuleParameter LINES = new RuleParameter("max-lines", 50, "");

    @Test
    public void firstMatchingSelectorWinsPerParameterAndAffectsAnalysisCache() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("CheckLongMethodRule.max-lines", "12");
        properties.put("JR_112.max-lines", "25");
        properties.put("LongMethodRule.level", "INFO");
        RuleSettings byName = RuleSettings.of(properties);
        RuleSettings byCode = RuleSettings.of(new LinkedHashMap<>(properties).reversed());

        assertThat(byName.value("jr:112", "LongMethodRule", LINES)).isEqualTo(12);
        assertThat(byCode.value("jr:112", "LongMethodRule", LINES)).isEqualTo(25);
        assertThat(byName.level("jr:112", "LongMethodRule")).contains(ErrorLevel.INFO);
        assertThat(byName.analysisKey()).isNotEqualTo(byCode.analysisKey());
    }

    @Test
    public void unrelatedLevelDoesNotChangeThePriorityOfTheThreshold() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("jr-112.level", "MINOR");
        properties.put("LongMethodRule.max-lines", "10");
        properties.put("jr-112.max-lines", "20");
        RuleSettings first = RuleSettings.of(properties);
        properties.remove("LongMethodRule.max-lines");
        properties.put("LongMethodRule.max-lines", "10");
        RuleSettings second = RuleSettings.of(properties);
        assertThat(first.value("jr:112", "LongMethodRule", LINES)).isEqualTo(10);
        assertThat(second.value("jr:112", "LongMethodRule", LINES)).isEqualTo(20);
        assertThat(first.analysisKey()).isNotEqualTo(second.analysisKey());
    }

    @Test
    public void ruleNamesStartingWithCheckSupportBothGenerationsOfNames() {
        RuleSettings settings = RuleSettings.of(Map.of(
                "CheckThenActRule.level", "MAJOR", "CheckCheckThenActRule.max-lines", "9"));
        assertThat(settings.level("jr:1", "CheckThenActRule")).contains(ErrorLevel.MAJOR);
        assertThat(settings.value("jr:1", "CheckThenActRule", LINES)).isEqualTo(9);
        assertThat(settings.level("jr:2", "CheckThenInsertRule")).isEmpty();
    }

    @Test
    public void numericDisplayOrderIsIndependentOfConfigurationAndLookupSyntax() {
        RuleCatalog catalog = new RuleCatalog(List.of(new LongMethodRule(), new TooManyParametersRule()),
                RuleSettings.of(Map.of("jr-112.level", "INFO", "JR_104.max-parameters", "9")));
        assertThat(catalog.findSettingsProblems()).isEmpty();
        assertThat(catalog.findCode("  checkLONGmethodrule ")).contains("jr:112");
        assertThat(catalog.findCode("JR:104")).contains("jr:104");
        assertThat(catalog.findCode("jr-104")).isEmpty();
        assertThat(catalog.describe(ScanOptions.defaults())).extracting(RuleInfo::code)
                .containsExactly("jr:104", "jr:112");
    }

    @Test
    public void preservesProblemOrderAndSkipsCommonValueWhenRuleHasOverride() {
        Map<String, String> common = new LinkedHashMap<>();
        common.put("max-lines", "-1");
        common.put("max-parameters", "bad");
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("invalid", "0");
        overrides.put("jr-7777.level", "INFO");
        overrides.put("jr-112.unknown", "5");
        RuleCatalog catalog = new RuleCatalog(List.of(new TooManyParametersRule(), new LongMethodRule()),
                RuleSettings.of(overrides, common));
        assertThat(catalog.findSettingsProblems()).satisfiesExactly(
                problem -> assertThat(problem).contains("zond.rule.invalid"),
                problem -> assertThat(problem).contains("zond.max-lines"),
                problem -> assertThat(problem).contains("zond.max-parameters"),
                problem -> assertThat(problem).contains("jr-7777"),
                problem -> assertThat(problem).contains("unknown"));
        RuleCatalog withOverrides = new RuleCatalog(List.of(new TooManyParametersRule(), new LongMethodRule()),
                RuleSettings.of(Map.of("jr-112.max-lines", "7", "TooManyParametersRule.max-parameters", "3"), common));
        assertThat(withOverrides.findSettingsProblems()).isEmpty();
    }

    @Test
    public void validationVisitsRuleParametersOnceForManySettings() {
        CountingRule rule = new CountingRule();
        Map<String, String> settings = new LinkedHashMap<>();
        for (int index = 0; index < 100; index++) {
            settings.put("unknown" + index + ".level", "INFO");
        }
        RuleCatalog catalog = new RuleCatalog(List.of(rule),
                RuleSettings.of(settings, Map.of("max-parameters", "5", "max-lines", "51")));
        int indexedCalls = rule.codeCalls;
        assertThat(catalog.findSettingsProblems()).hasSize(100);
        assertThat(rule.parameterCalls).isOne();
        assertThat(rule.codeCalls - indexedCalls).isOne();
    }

    public static final class CountingRule extends TooManyParametersRule {
        private int parameterCalls;
        private int codeCalls;

        @Override
        public List<RuleParameter> parameters() {
            parameterCalls++;
            return super.parameters();
        }

        @Override
        public String code() {
            codeCalls++;
            return super.code();
        }
    }
}
