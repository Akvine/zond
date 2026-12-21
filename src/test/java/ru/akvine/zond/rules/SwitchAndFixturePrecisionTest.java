package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.SwitchFallThroughRule;
import ru.akvine.zond.rules.logical.SwitchWithoutDefaultRule;
import ru.akvine.zond.rules.performance.InMemoryWorkbookRule;
import ru.akvine.zond.rules.security.DisabledSecurityRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class SwitchAndFixturePrecisionTest {
    @Test
    public void resultIsInitializedBeforeSpecialCasesOrReturnedAfterEnclosingIf() {
        String code = """
                class Reader {
                    public Object read(String type) {
                        Object result = defaultRead();
                        switch (type) {
                            case "xml": result = xml(); break;
                            case "time": result = date(); break;
                        }
                        return result;
                    }
                    public int status(int code) {
                        if (code > 0) {
                            switch (code) {
                                case 1: return 1;
                                case 2: return -1;
                            }
                        }
                        return 0;
                    }
                }
                """;
        SwitchWithoutDefaultRule rule = new SwitchWithoutDefaultRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("defaultRead()", "null"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, code.replace("case 2: return -1;", "case 2: process(); break;"))).containsExactly(12);
    }

    @Test
    public void failedParsingCanUseAnExplicitDefaultValue() {
        String code = """
                class Reader {
                    public String read(int mode) {
                        String value;
                        switch (mode) {
                            case 1:
                                try { value = parse(); break; }
                                catch (Exception ex) { log.debug("Using fallback"); }
                            default: value = fallback();
                        }
                        return value;
                    }
                }
                """;
        SwitchFallThroughRule rule = new SwitchFallThroughRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("value = parse(); break;", "value = parse();"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, code.replace("default:", "case 2:"))).containsExactly(5);
    }

    @Test
    public void configurationMustBelongToTheTestSourceSet() {
        String body = """
                @TestConfiguration class Setup {
                    public void configure(HttpSecurity http) {
                        http.authorizeRequests().anyRequest().permitAll().and().csrf().disable();
                    }
                }
                """;
        Path test = Path.of("src/test/java/example/Setup.java");
        DisabledSecurityRule rule = new DisabledSecurityRule();
        assertThat(RuleTests.check(rule, test, body)).isEmpty();
        assertThat(RuleTests.check(rule, test, body.replace("@TestConfiguration", "@Configuration"))).hasSize(2);
        assertThat(RuleTests.check(rule, Path.of("src/main/java/example/Setup.java"), body)).hasSize(2);
    }

    @Test
    public void serializingAnEmptyWorkbookIsNotALargeExport() {
        String code = """
                class WorkbookTest {
                    @Test public void verify() {
                        Workbook sheet = new XSSFWorkbook();
                        assertThat(convert.toByteArray(sheet)).isNotEmpty();
                    }
                }
                """;
        InMemoryWorkbookRule rule = new InMemoryWorkbookRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("convert.toByteArray", "export.fill"))).containsExactly(3);
        assertThat(RuleTests.lines(rule, code.replace("@Test ", ""))).containsExactly(3);
    }
}
