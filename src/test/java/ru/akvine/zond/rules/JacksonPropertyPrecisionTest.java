package ru.akvine.zond.rules;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.rules.security.UnboundedRequestCollectionRule;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

public class JacksonPropertyPrecisionTest {
    private static final String SENTINEL = "fictional-test-sentinel";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BASE = """
            import java.util.*;
            import com.fasterxml.jackson.annotation.*;
            import org.springframework.web.bind.annotation.*;
            import tools.jackson.databind.ObjectMapper;
            %s
            @RestController class Service {
                @PostMapping public void submit(@RequestBody Envelope input) {}
                public void show(Envelope input, org.slf4j.Logger logger, ObjectMapper mapper) throws Exception {
                    logger.info("{}", mapper.writeValueAsString(input));
                }
            }
            """;

    public static class ReadOnly {
        public String state = "OK";
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public List<String> data;
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public String password = SENTINEL;
    }

    public static class WriteOnly {
        public String state = "OK";
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        public List<String> data;
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        public String password = SENTINEL;
    }

    @JsonIgnoreProperties({"items", "token"})
    public static class HiddenName {
        public String state = "OK";
        @JsonProperty("items")
        public List<String> data;
        @JsonProperty("token")
        public String password = SENTINEL;
    }

    @JsonIgnoreProperties({"data", "password"})
    public static class OldName {
        public String state = "OK";
        @JsonProperty("items")
        public List<String> data;
        @JsonProperty("token")
        public String password = SENTINEL;
    }

    public static class IgnoredSetter {
        public String state = "OK";
        public List<String> data;
        public String password = SENTINEL;

        @JsonIgnore
        public void setData(List<String> value) {
            data = value;
        }

        @JsonIgnore
        public void setPassword(String value) {
            password = value;
        }
    }

    public static Stream<Arguments> mapping() {
        String fields = "class Envelope { public String state; %s public List<String> data; %s public String password; }";
        String read = "@JsonProperty(access=JsonProperty.Access.READ_ONLY)";
        String write = "@JsonProperty(access=JsonProperty.Access.WRITE_ONLY)";
        String renamed = fields.formatted("@JsonProperty(\"items\")", "@JsonProperty(\"token\")");
        return Stream.of(
                arguments(new ReadOnly(), fields.formatted(read, read), "data"),
                arguments(new WriteOnly(), fields.formatted(write, write), "data"),
                arguments(new HiddenName(), "@JsonIgnoreProperties({\"items\", \"token\"}) " + renamed, "items"),
                arguments(new OldName(), "@JsonIgnoreProperties({\"data\", \"password\"}) " + renamed, "items"),
                arguments(new IgnoredSetter(), """
                        class Envelope {
                            public List<String> data;
                            public String password;
                            @JsonIgnore public void setData(List<String> x) { data = x; }
                            @JsonIgnore public void setPassword(String x) { password = x; }
                        }
                        """, "data"));
    }

    @ParameterizedTest
    @MethodSource("mapping")
    public void verifiesBothDirectionsAgainstObjectMapper(Object output, String source, String property)
            throws ReflectiveOperationException {
        String json = "{\"" + property + "\":[\"one\"]}";
        Object input = MAPPER.readValue(json, output.getClass());
        boolean supplied = input.getClass().getField("data").get(input) != null;
        boolean logged = MAPPER.writeValueAsString(output).contains(SENTINEL);
        String code = BASE.formatted(source);
        assertThat(RuleTests.lines(new UnboundedRequestCollectionRule(), code).size())
                .as("Jackson input").isEqualTo(supplied ? 1 : 0);
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), code).size())
                .as("Jackson output").isEqualTo(logged ? 1 : 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "record Envelope(@JsonIgnore List<String> data) {}",
            "record Envelope(@JsonProperty(access=JsonProperty.Access.READ_ONLY) List<String> data) {}",
            "class Envelope { @JsonIgnore public Child detail; } class Child { public List<String> data; }",
            "class Envelope { public transient List<String> data; }",
            "@JsonIgnoreProperties(value={\"data\"}, allowGetters=true) class Envelope { public List<String> data; }"
    })
    public void excludesOnlyInputsHiddenFromJson(String dto) {
        Rule rule = new UnboundedRequestCollectionRule();
        assertThat(RuleTests.lines(rule, BASE.formatted(dto))).isEmpty();
        assertThat(RuleTests.lines(rule, BASE.formatted(dto).replace("@RequestBody", "@ModelAttribute"))).hasSize(1);
    }

    @Test
    public void explicitSetterCanRestoreDeserializationAfterAnIgnoredGetter() {
        String dto = """
                class Envelope {
                    private List<String> data;
                    @JsonIgnore public List<String> getData() { return data; }
                    @JsonProperty public void setData(List<String> values) { data = values; }
                }
                """;
        Rule rule = new UnboundedRequestCollectionRule();
        assertThat(RuleTests.lines(rule, BASE.formatted(dto))).hasSize(1);
        assertThat(RuleTests.lines(rule, BASE.formatted(dto.replace("@JsonProperty ", "")))).isEmpty();
    }
}
