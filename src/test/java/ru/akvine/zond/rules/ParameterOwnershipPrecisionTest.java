package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.TooManyParametersRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ParameterOwnershipPrecisionTest {
    @Test
    public void aContractInheritedThroughAnotherInterfaceIsReportedOnce() {
        String body = """
                interface Api<T> {
                    public void fetch(T term, int a, int b, int c, int d);
                }
                interface Client extends Api<String> {
                    @GetMapping public void fetch(String term, int a, int b, int c, int d);
                }
                class Implementation implements Client {
                    public void fetch(String term, int a, int b, int c, int d) {}
                    public void fetch(Integer term, int a, int b, int c, int d) {}
                }
                """;
        assertThat(RuleTests.lines(new TooManyParametersRule(), body)).containsExactly(2, 9);
    }

    @Test
    public void overloadedMethodsAndFrameworkSignaturesKeepDistinctAdvice() {
        String code = """
                class Config {
                    @Bean public Client build(Opts a, Config b, Args c, int d, int e) { return null; }
                    @PostMapping public void add(String a, String b, int c, int d, int e) {}
                    private void save(String a, String b, int c, int d, int e) {}
                }
                """;
        List<Violation> reports = RuleTests.check(new TooManyParametersRule(), code);
        assertThat(reports).extracting(Violation::line).containsExactly(2, 3, 4);
        assertThat(reports.getFirst().message()).contains("Spring").doesNotContain("перестановки");
        assertThat(reports.getFirst().confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(reports.get(1).message()).contains("HTTP");
        assertThat(reports.getLast().message()).contains("перестановки");
    }
}
