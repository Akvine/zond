package ru.akvine.zond.rules;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import ru.akvine.zond.rules.logical.LogPlaceholderMismatchRule;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

public class LogTemplatePrecisionTest {
    private static final String SAMPLE = """
            class Client {
                public static final String TWO = "{} {}";
                org.slf4j.Logger log;
                public void run(org.slf4j.Marker m, Throwable failure, String x, String y, Object[] unknown) {
                    %s;
                }
            }
            """;

    public static Stream<Arguments> templates() {
        return Stream.of(
                arguments("log.info(m,\"{}\",x)",
                        "log.info(m,\"{}\",x,y)"),
                arguments("log.info(m,\"done\",failure)",
                        "log.info(m,\"{}\",failure)"),
                arguments("log.info(TWO,x,y)",
                        "log.info(TWO,x)"),
                arguments("log.info(\"{}\"+\" {}\",x,y)",
                        "log.info(\"{}\"+\" {}\",x)"),
                arguments("log.info(TWO,new Object[]{x,y})",
                        "log.info(TWO,new Object[]{x})"),
                arguments("Object[] fields={x,y};log.info(TWO,fields)",
                        "Object[] fields={x,y};log.info(\"{}\",fields)"),
                arguments("log.info(\"{}\",(Object)new Object[]{x,y})",
                        "log.info(TWO,(Object)new Object[]{x,y})"),
                arguments("log.info(\"{}\",new Object[]{x,failure})",
                        "log.info(TWO,new Object[]{x,failure})"),
                arguments("log.info(TWO,unknown)",
                        "log.info(TWO,x,x,x)"),
                arguments("log.info(\"{}\",new int[]{1,2})",
                        "log.info(TWO,new int[]{1,2})"),
                arguments("log.atInfo().log(\"{}\",x)",
                        "log.atInfo().log(\"{}\",x,y)"),
                arguments("log.atInfo().addKeyValue(\"task\",x).log(\"done\")",
                        "log.atInfo().addKeyValue(\"task\",x).log(\"{}\")"),
                arguments("log.atWarn().setCause(failure).log(\"done\")",
                        "log.atWarn().setCause(failure).log(\"{}\")"),
                arguments("log.atError().setMessage(TWO).addArgument(x).addArgument(y).log()",
                        "log.atError().setMessage(TWO).addArgument(x).log()"),
                arguments("log.atError().addArgument(x).log(TWO,y)",
                        "log.atError().addArgument(x).log(TWO)"),
                arguments("log.atInfo().addArgument(()->x).log(\"{}\")",
                        "log.atInfo().addArgument(()->x).log(\"done\")"),
                arguments("log.atInfo().addMarker(m).log(\"{} {}\",x,y)",
                        "log.atInfo().addMarker(m).log(\"{}\",x,y)"),
                arguments("log.atInfo().log(\"error\", failure)",
                        "log.atInfo().log(\"{}\",failure)"),
                arguments("log.warn(\"failed\",failure)",
                        "log.warn(\"failed {}\",failure)"),
                arguments("String error=x;log.error(\"{}\",error)",
                        "String error=x;log.error(\"oops\",error)"),
                arguments("java.util.logging.Logger other=null;other.info(\"{}\")",
                        "log.info(\"{}\")"),
                arguments("log.warn(\"{}\",x, failure)",
                        "log.warn(\"{} {}\",x,failure)"));
    }

    @ParameterizedTest
    @MethodSource("templates")
    public void verifiesOnlyArgumentsUsedForMessageFormatting(String valid, String invalid) {
        LogPlaceholderMismatchRule rule = new LogPlaceholderMismatchRule();
        assertThat(RuleTests.lines(rule, SAMPLE.formatted(valid))).isEmpty();
        assertThat(RuleTests.lines(rule, SAMPLE.formatted(invalid))).containsExactly(5);
    }
}
