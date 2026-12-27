package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class NumberParserPrecisionTest {
    private static final String METHOD = """
            class Reader {
                public Number read(String input, int primitive) {
                    %s
                }
            }
            """;
    private final UnhandledNumberFormatRule rule = new UnhandledNumberFormatRule();

    @Test
    public void verifiesRadixUnsignedAndSlicesAgainstTheJdk() {
        assertThat(Integer.parseInt("08")).isEqualTo(8);
        assertThatThrownBy(() -> Integer.decode("08")).isInstanceOf(NumberFormatException.class);
        assertThat(Integer.parseUnsignedInt("4294967295")).isEqualTo(-1);
        assertThat(Long.parseUnsignedLong("18446744073709551615")).isEqualTo(-1L);
        assertThatThrownBy(() -> Long.parseUnsignedLong("18446744073709551616"))
                .isInstanceOf(NumberFormatException.class);
        assertThatThrownBy(() -> Long.valueOf("40817810099910004312")).isInstanceOf(NumberFormatException.class);
        assertThat(Integer.parseInt("[42]", 1, 3, 10)).isEqualTo(42);
        assertThatThrownBy(() -> Integer.parseInt("[42]", 1, 4, 10)).isInstanceOf(NumberFormatException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Byte.valueOf(\"128\")", "Short.valueOf(\"-32769\")", "Long.valueOf(\"40817810099910004312\")",
            "Integer.valueOf(\"110\", 1)", "Double.valueOf(\"nan\")", "Float.valueOf(\"1,50\")",
            "Long.parseUnsignedLong(\"18446744073709551616\")", "Integer.parseUnsignedInt(\"-0\")",
            "Integer.parseUnsignedInt(\"100000000\",16)", "Long.decode(\"0x-2\")", "Integer.decode(\"08\")",
            "Byte.decode(\"#ff\")", "Short.decode(\"0x8000\")", "Integer.parseInt(\"abc\", 1, 1, 16)",
            "Integer.parseUnsignedInt(\"abc\", 0, 3, 10)", "Long.parseLong(\"1x2\",0,2,10)",
            "Long.valueOf(\"12\" + \"x\")", "Long.parseLong(\"   \".strip())",
            "Integer.valueOf(input, 37)", "Integer.parseUnsignedInt(input, -1)"
    })
    public void detectsGuaranteedFailures(String expression) {
        List<Violation> findings = RuleTests.check(rule, METHOD.formatted("return " + expression + ";"));
        assertThat(findings).extracting(Violation::confidence).containsExactly(Confidence.CONFIRMED);
        assertThat(RuleTests.lines(rule, METHOD.formatted("try { return " + expression
                + "; } catch (IllegalArgumentException ex) { return null; }"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Integer.valueOf(primitive)", "Float.valueOf(primitive)", "Byte.valueOf((byte)primitive)",
            "Long.valueOf(primitive)", "Double.valueOf(primitive)", "Long.decode(\"077\")",
            "Integer.valueOf(\"+10\",2)", "Integer.parseUnsignedInt(\"FFFFFFFF\", 16)",
            "Long.parseUnsignedLong(\"18446744073709551615\")", "Integer.parseInt(\"1\" + \"5\")",
            "Integer.parseInt(\"12\" + 3)", "Long.parseLong(\"1\" + 4L)",
            "Integer.parseInt(\"[1ff]\",1,4,16)", "Long.parseUnsignedLong(\"A+11\",1,4,10)",
            "Integer.valueOf(String.valueOf(primitive))", "Double.valueOf(\"0x1.0p-2\")",
            "Integer.valueOf(\"1.2\".replace(\".\", \"\"))", "Integer.valueOf(\"123\".substring(1))",
            "Long.parseLong(Integer.toUnsignedString(primitive))", "Integer.parseUnsignedInt(Integer.toUnsignedString(primitive))",
            "Double.valueOf(\" 12.35 \".trim())", "Long.valueOf(\"９８７\")"
    })
    public void distinguishesBoxingAndActualStringGrammar(String expression) {
        assertThat(RuleTests.lines(rule, METHOD.formatted("return " + expression + ";"))).isEmpty();
    }

    @Test
    public void importAndShadowingArePartOfTheContract() {
        String body = METHOD.formatted("return valueOf(\"not-a-number\");");
        assertThat(RuleTests.lines(rule, "import static java.lang.Integer.valueOf;\n" + body)).hasSize(1);
        assertThat(RuleTests.lines(rule, "import static java.lang.Integer.*;\n" + body)).hasSize(1);
        assertThat(RuleTests.lines(rule, "import static custom.Integer.valueOf;\n" + body)).isEmpty();
        assertThat(RuleTests.lines(rule, "import static java.lang.Integer.*;\n" + body.replace("class Reader {",
                "class Reader { public Integer valueOf(String text) { return 1; }"))).isEmpty();
        assertThat(RuleTests.lines(rule, "import custom.Integer;\n" + body.replace("valueOf(", "Integer.valueOf(")))
                .isEmpty();
        assertThat(RuleTests.lines(rule, METHOD.formatted("if (false) { return Long.decode(\"x\"); } return null;")))
                .isEmpty();
    }

    @Test
    public void unsignedLimitAndSignsAreValidatedIndependently() {
        String source = METHOD.formatted("""
                if (input.matches("[0-9]{1,19}")) { Long.parseUnsignedLong(input); }
                if (input.matches("[0-9]{1,20}")) { Long.parseUnsignedLong(input); }
                if (input.matches("[0-9]{1,10}")) { Integer.parseUnsignedInt(input); }
                if (input.matches("[0-9]{1,9}")) { Integer.valueOf(input); }
                Integer.parseUnsignedInt(Integer.toString(primitive));
                Long.parseLong(Long.toUnsignedString((long)primitive));
                return 0;
                """);
        List<Violation> result = RuleTests.check(rule, source);
        assertThat(result).extracting(Violation::line).containsExactly(4, 5, 7, 8);
        assertThat(result.get(0).message()).contains("18446744073709551615");
        assertThat(result.get(1).message()).contains("4294967295");
    }

    @Test
    public void validationRequiresAnEquivalentParserAndStableInput() {
        String source = METHOD.formatted("""
                try { Integer.parseInt(input); }
                catch (NumberFormatException rejected) { throw new IllegalArgumentException(rejected); }
                return Integer.valueOf(input);
                """);
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("Integer.valueOf", "Long.valueOf"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("Integer.valueOf", "Integer.parseUnsignedInt"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("Integer.valueOf", "Integer.decode"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("return Integer.valueOf", "input = rewrite(input); return Integer.valueOf"))).hasSize(1);
    }
}
