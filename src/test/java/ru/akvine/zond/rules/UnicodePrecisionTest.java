package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.CharacterTableIndexRule;
import ru.akvine.zond.rules.logical.CodePointPositionRule;
import ru.akvine.zond.rules.logical.IndexOutOfBoundsRule;
import ru.akvine.zond.rules.logical.IndexWithoutLengthCheckRule;
import ru.akvine.zond.rules.logical.LateIndexGuardRule;
import ru.akvine.zond.rules.logical.NarrowedCodePointRule;
import ru.akvine.zond.rules.logical.NarrowingCastRule;
import ru.akvine.zond.services.FindingFilters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class UnicodePrecisionTest {
    private static String sample(String body) {
        return """
                import java.util.*;
                class Text {
                    public void read(String text, String other) {
                        %s
                    }
                }
                """.formatted(body);
    }

    @Test
    public void verifiesTheContractsWithASupplementaryCharacter() {
        String text = Character.toString(0x1F600);
        assertThat(text).hasSize(2);
        int n = text.codePointCount(0, text.length());
        assertThat(n).isOne();
        assertThat(text.substring(0, n)).isNotEqualTo(text);
        assertThat(text.substring(0, text.offsetByCodePoints(0, n))).isEqualTo(text);
        assertThat((int) (char) text.codePointAt(0)).isNotEqualTo(text.codePointAt(0));
        assertThat(new StringBuilder().appendCodePoint(text.codePointAt(0)).toString()).isEqualTo(text);
        int[] counts = new int[26];
        assertThatThrownBy(() -> counts['A' - 'a']++).isInstanceOf(ArrayIndexOutOfBoundsException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"c >= 'a' && c <= 'z'", "c >= 97 && 123 > c", "'a' <= c && 'z' >= c"})
    public void rangeRequiresBothBoundsOfTheSameValue(String condition) {
        CharacterTableIndexRule rule = new CharacterTableIndexRule();
        String source = sample("int[] t = new int[26]; for (char c : text.toCharArray()) {"
                + " if (GUARD) { t[c - 'a']++; } }");
        assertThat(RuleTests.lines(rule, source.replace("GUARD", condition))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("GUARD", "c < 123"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, source.replace("GUARD", "c >= 'a' && c <= 123"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, source.replace("GUARD", "Character.isLowerCase(c)"))).containsExactly(4);
    }

    @Test
    public void verifiesTheWholeInputOnlyWhenTheValidatedStringReachesTheTable() {
        CharacterTableIndexRule rule = new CharacterTableIndexRule();
        String source = sample("if (!text.matches(\"[a-z]+\")) { return; } int[] counts = new int[26]; "
                + "for (char c : text.toCharArray()) { counts[c - 'a']++; }");
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("[a-z]", "[a-zA-Z]"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, source.replace("text.matches", "other.matches"))).containsExactly(4);
    }

    @Test
    public void codePointsCanExceedTheRangeOfCharAndCharStreamsCannot() {
        CharacterTableIndexRule rule = new CharacterTableIndexRule();
        String source = sample("int[] t = new int[65536]; text.codePoints().forEach(cp -> { t[cp]++; });");
        assertThat(RuleTests.lines(rule, source)).containsExactly(4);
        assertThat(RuleTests.lines(rule, source.replace("codePoints", "chars"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace(".forEach", ".filter(cp -> cp < 65536).forEach"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace(".forEach", ".filter(cp -> cp <= 65536).forEach")))
                .containsExactly(4);
    }

    @Test
    public void verifiesOffsetAndCountUnitsIncludingAliases() {
        CodePointPositionRule units = new CodePointPositionRule();
        String source = sample("int n = (int) text.codePoints().count(); text.substring(n);");
        assertThat(RuleTests.lines(units, source)).containsExactly(4);
        assertThat(RuleTests.lines(units, source.replace("substring(n)", "substring(text.offsetByCodePoints(0,n))")))
                .isEmpty();
        assertThat(RuleTests.lines(units, source.replace("text.substring", "other.substring"))).isEmpty();
        assertThat(RuleTests.lines(new NarrowingCastRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new NarrowingCastRule(),
                source.replace(".count()", ".flatMap(cp -> other.chars()).count()"))).containsExactly(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Character.isBmpCodePoint(cp)", "!Character.isSupplementaryCodePoint(cp)",
            "cp <= Character.MAX_VALUE", "cp < 0x10000"})
    public void narrowingIsSafeOnTheBasicPlane(String condition) {
        NarrowedCodePointRule rule = new NarrowedCodePointRule();
        String prefix = "if (text.isEmpty()) { return; } int cp = text.codePointAt(0); ";
        assertThat(RuleTests.lines(rule, sample(prefix + "char c = (char) cp;"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, sample(prefix + "if (" + condition + ") { char c = (char) cp; }"))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(prefix + "if (cp <= 65536) { char c = (char) cp; }"))).containsExactly(4);
    }

    @Test
    public void countsTheMinimumLengthOfAnAppendAndKeepsCapacitySeparate() {
        IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();
        String code = sample("String s = new StringBuilder(9).appendCodePoint(0x1F600).toString(); s.codePointAt(1);");
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("0x1F600", "65"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, code.replace(".appendCodePoint(0x1F600)", ""))).containsExactly(4);
    }

    @Test
    public void checksShortCircuitOrderAndEarlierBoundsOnTheSameReceiver() {
        LateIndexGuardRule rule = new LateIndexGuardRule();
        String prefix = "int i = 0; ";
        String reversed = "while (text.charAt(i) == '0' && i < text.length()) { ++i; }";
        assertThat(RuleTests.lines(rule, sample(prefix + reversed))).containsExactly(4);
        assertThat(RuleTests.lines(rule, sample(prefix + reversed.replace("text.length", "other.length")))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(prefix + "while (i < text.length() && text.charAt(i) == '0') { ++i; }")))
                .isEmpty();
        String check = "if (text.charAt(i) != '0' || text.length() <= i) { return; }";
        assertThat(RuleTests.lines(rule, sample(prefix + check))).containsExactly(4);
        assertThat(RuleTests.lines(rule, sample(prefix + "if (i >= text.length()) { return; } " + check))).isEmpty();
    }

    @Test
    public void onlyOneWarningPerReadAndBothRulesWorkIndividually(@TempDir Path root) throws IOException {
        String code = sample("int[] t = new int[26]; for (char c : text.toCharArray()) { t[c - 'a']++; }");
        SourceFile source = RuleTests.parse(Files.writeString(root.resolve("Text.java"), code), code);
        CharacterTableIndexRule alphabet = new CharacterTableIndexRule();
        IndexOutOfBoundsRule general = new IndexOutOfBoundsRule();
        FindingFilters filters = new FindingFilters(ScanOptions.defaults(), List.of(alphabet, general));
        ScanContext context = new ScanContext(root, List.of(source), List.of(), List.of());
        List<Violation> issues = new ArrayList<>(alphabet.check(source));
        assertThat(filters.select(issues, context).violations()).hasSize(1);
        List<Violation> range = general.check(source);
        assertThat(filters.select(range, context).violations()).hasSize(1);
        issues.addAll(range);
        assertThat(filters.select(issues, context).violations()).hasSize(1)
                .allSatisfy(issue -> assertThat(issue.ruleCode()).isEqualTo(general.code()));
    }
}
