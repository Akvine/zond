package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepeatedDecodingRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class RepeatedDecodingTest {
    private static final String DECODE = """
            import java.util.*;
            import com.fasterxml.jackson.databind.ObjectMapper;
            class Data {
                private final ObjectMapper json = new ObjectMapper();
                public int cost(String source, List<String> rows, boolean use) throws Exception {
                    int n = 0;
                    %s
                    return n;
                }
                private byte[] unpack(String input) { return read(input); }
                private byte[] read(String data) { return Base64.getUrlDecoder().decode(data); }
            }
            """;

    public List<Violation> scan(String body) {
        return RuleTests.check(new RepeatedDecodingRule(), DECODE.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Base64.getDecoder().decode(source)", "HexFormat.of().parseHex(source)",
            "json.readTree(source)", "json.readValue(source, String.class)", "unpack(source)"})
    public void repeatedDecodingEvenBehindForwarders(String expression) {
        assertThat(scan("for (String row : rows) { consume(" + expression + ", row); }")).hasSize(1);
    }

    @Test
    public void separateCallsThroughTwoHelpers() {
        Violation report = scan("n += unpack(source).length; n += unpack(source).length;").getFirst();
        assertThat(report.evidence().basis()).isEqualTo(FindingEvidence.Kind.CALL_CHAIN);
        assertThat(report.evidence().origins()).hasSize(3);
        assertThat(report.message()).contains("Base64", "блока");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (String row : rows) { n += unpack(row).length; }",
            "for (String row : rows) { n += json.readTree(row).size(); }",
            "if (use) { n += unpack(source).length; } else { n += unpack(source).length; }",
            "n += unpack(source).length; source = rows.get(0); n += unpack(source).length;",
            "rows.stream().map(row -> unpack(source));",
            "for (String row : rows) { if (use) { n += unpack(source).length; break; } }",
            "for (String row : rows) { json.registerModule(module); n += json.readTree(source).size(); }",
            "json.readValue(source, Integer.class); json.readValue(source, Long.class);",
            "Base64.getDecoder().decode(source); Base64.getUrlDecoder().decode(source);",
            "java.io.InputStream input = open(); json.readTree(input); json.readTree(input);",
            "for (String row : List.of(\"x\")) { n += unpack(source).length; }"})
    public void distinctReads(String body) {
        assertThat(scan(body)).isEmpty();
    }

    @Test
    public void methodNamesOnUserTypesAreNotLibraryCalls() {
        String code = DECODE.formatted("json.readTree(source); json.readTree(source);")
                .replace("import com.fasterxml.jackson.databind.ObjectMapper;", "class ObjectMapper {}");
        assertThat(RuleTests.check(new RepeatedDecodingRule(), code)).isEmpty();
    }
}
