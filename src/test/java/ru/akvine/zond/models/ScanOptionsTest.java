package ru.akvine.zond.models;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.ErrorLevel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScanOptionsTest {

    @Test
    public void expandsPrivacyWithoutChangingThresholdsOrReEnablingDisabledRules() {
        ScanOptions options = ScanOptions.parse("jr:155", "MAJOR").withOnlyRules(" PRIVACY, jr:1; privacy ");
        assertThat(options.onlyRules()).contains("jr:19", "jr:155", "jr:1280", "jr:1281", "jr:1282",
                "jr:1283", "jr:1284", "jr:1285", "jr:1").doesNotContain("privacy");
        assertThat(options.allows("jr:19", "HardcodedCredentialsRule", ErrorLevel.CRITICAL)).isTrue();
        assertThat(options.allows("jr:155", "SensitiveDataLoggingRule", ErrorLevel.CRITICAL)).isFalse();
        assertThat(options.allows("jr:1", "TransactionOnPrivateMethodRule", ErrorLevel.INFO)).isFalse();
        assertThat(options.allows("jr:40", "MagicNumberRule", ErrorLevel.CRITICAL)).isFalse();
    }

    @Test
    public void defaultsAllowEverything() {
        ScanOptions options = ScanOptions.defaults();

        assertThat(options.allows("jr:40", "MagicNumberRule", ErrorLevel.INFO)).isTrue();
        assertThat(options.allows("jr:1", "TransactionOnPrivateMethodRule", ErrorLevel.CRITICAL)).isTrue();
    }

    @Test
    public void disablesRulesByCodeAndByName() {
        ScanOptions options = ScanOptions.parse(" JR:40, checkTodoCommentRule ;jr:41", "");

        assertThat(options.allows("jr:40", "MagicNumberRule", ErrorLevel.INFO)).isFalse();
        assertThat(options.allows("jr:41", "TodoCommentRule", ErrorLevel.INFO)).isFalse();
        assertThat(options.allows("jr:42", "NamingConventionRule", ErrorLevel.INFO)).isTrue();
    }

    @Test
    public void keepsOnlyLevelsAtOrAboveThreshold() {
        ScanOptions options = ScanOptions.parse("", "major");

        assertThat(options.allows("jr:1", "A", ErrorLevel.CRITICAL)).isTrue();
        assertThat(options.allows("jr:1", "A", ErrorLevel.MAJOR)).isTrue();
        assertThat(options.allows("jr:1", "A", ErrorLevel.MINOR)).isFalse();
        assertThat(options.allows("jr:1", "A", ErrorLevel.INFO)).isFalse();
    }

    @Test
    public void rejectsUnknownLevelWithListOfValidOnes() {
        assertThatThrownBy(() -> ScanOptions.parse("", "HIGH"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'HIGH'")
                .hasMessageContaining("CRITICAL, MAJOR, MINOR, INFO");
    }
}
