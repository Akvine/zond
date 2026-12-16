package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.performance.ThreadConfinedStringBufferRule;

import static org.assertj.core.api.Assertions.assertThat;

public class LocalBuffersAccuracyTest {
    private final ThreadConfinedStringBufferRule rule = new ThreadConfinedStringBufferRule();

    @Test
    public void detectsChainedAppendAndCopyToString() {
        String code = """
                class Printer {
                    String format(String input) {
                        StringBuffer out = new StringBuffer(input.length());
                        return out.append("[").append(input).append("]").toString();
                    }
                    String repeat(String input, int repeats) {
                        final java.lang.StringBuffer copy = new java.lang.StringBuffer();
                        for (int i = 0; i < repeats; i++) {
                            copy.append(input);
                        }
                        return new String(copy);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(3, 7);
        assertThat(RuleTests.lines(rule, code.replace("StringBuffer", "StringBuilder"))).isEmpty();
    }

    @Test
    public void excludesEscapedAliasedReassignedAndSharedReceivers() {
        String code = """
                class Shared {
                    private final StringBuffer field = new StringBuffer();
                    Object format(String input) {
                        StringBuffer out = new StringBuffer();
                        out.append(input);
                        USE
                        return out.toString();
                    }
                }
                """;
        for (String use : new String[] {
                "save(out);", "save(out.append(input));", "StringBuffer alias = out;",
                "Runnable action = () -> out.append(input);", "Consumer<String> sink = out::append;",
                "synchronized (out) { out.append(input); }", "out = field;",
                "Object listener = new Object() { void run() { out.append(input); } };"
        }) {
            assertThat(RuleTests.lines(rule, code.replace("USE", use))).as(use).isEmpty();
        }
        assertThat(RuleTests.lines(rule, code.replace("USE", "").replace("out.toString()", "out"))).isEmpty();
    }

    @Test
    public void skipsCustomTypesAndUnsupportedBufferMethods() {
        String code = """
                class Printer {
                    String format() {
                        StringBuffer out = new StringBuffer();
                        out.append("ok");
                        return out.toString();
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, "import app.StringBuffer;" + code)).isEmpty();
        assertThat(RuleTests.lines(rule, "class StringBuffer {}" + code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("return out", "out.notify(); return out"))).isEmpty();
    }

    @Test
    public void repeatedNamesInSeparateBlocksDoNotAlias() {
        assertThat(RuleTests.lines(rule, """
                class Printer {
                    void format(boolean verbose) {
                        if (verbose) {
                            StringBuffer out = new StringBuffer();
                            out.append(1);
                            save(out);
                        } else {
                            StringBuffer out = new StringBuffer();
                            out.append(2);
                            save(out.toString());
                        }
                    }
                }
                """)).containsExactly(8);
    }

    @Test
    public void publicAppendHelperOnlyGetsOptionalOverloadAdvice() {
        String code = """
                class Printer {
                    public static void encode(StringBuffer out, String text) {
                        out.append(text);
                    }
                }
                """;
        assertThat(RuleTests.check(rule, code)).singleElement().satisfies(violation -> {
            assertThat(violation.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(violation.message()).contains("перегрузку", "существующую сигнатуру");
        });
        String overload = "public static void encode(StringBuilder out, String text) { out.append(text); }";
        assertThat(RuleTests.lines(rule, code.replace("class Printer {", "class Printer { " + overload))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("out.append", "save(out); out.append"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("out.append", "out.setLength(0); out.append"))).isEmpty();
    }
}
