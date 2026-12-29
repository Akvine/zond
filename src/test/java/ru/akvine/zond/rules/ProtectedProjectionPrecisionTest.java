package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.InheritedRenderingPrecisionTest.Example;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SecretInToStringRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.InheritedRenderingPrecisionTest.check;

/** Сопоставляет доказательство маскировки со значениями в событиях Logback после заполнения DTO. */
public class ProtectedProjectionPrecisionTest {
    private static final String MASK = """
            public static String mask(String source) { return "***"; }
            public static String pass(String source) { return source; }
            public static String maskByNameOnly(String source) { return source; }
            """;
    private static final String FIELD = """
            @Data public static class Child {
                private String password;
                private String email;
            """;
    private static final String SEED = """
            public static void seed(Child other, String text) {
                other.setPassword(mask(text));
                other.setEmail(mask(text));
            }
            """;
    private static final String FACTORY = "Child.make(password, email, status)";

    public static Example written(String declaration, String statement, boolean masked) {
        String body = """
                    public static Child make(String password, String email, String status) {
                        %s
                    }
                }
                """.formatted(statement.replace("KEY", masked ? "pass(mask(password))" : "maskByNameOnly(password)")
                .replace("ADDRESS", masked ? "email" : "mask(email)"));
        return new Example(declaration + MASK + body, "Child", FACTORY);
    }

    @Test
    public void explicitWritesDoNotHideOtherSources(@TempDir Path temp) throws Exception {
        List<Example> cases = new ArrayList<>();
        for (boolean masked : List.of(true, false)) {
            for (String body : List.of(
                    "Child item = new Child(); item.setPassword(KEY); item.setEmail(ADDRESS); return item;",
                    "Child item = new Child(); item.password = KEY; item.email = ADDRESS; return item;",
                    "Child item = new Child(); String arg = Objects.requireNonNull(KEY); "
                            + "item.setPassword(arg); item.setEmail(ADDRESS); return item;")) {
                cases.add(written(FIELD + SEED, body, masked));
            }
            cases.add(written("@Accessors(chain = true) " + FIELD + SEED,
                    "return new Child().setPassword(KEY).setEmail(ADDRESS);", masked));
            cases.add(written("@Builder " + FIELD + SEED,
                    "return Child.builder().password(KEY).email(ADDRESS).build();", masked));
            for (String type : List.of("@AllArgsConstructor " + FIELD + SEED,
                    "public record Child(String password, String email) {",
                    "@Value public static class Child { String password; String email;",
                    FIELD + """
                            public Child(String key, String address) { this(0, key, address); }
                            public Child(int id, String key, String address) {
                                this.password = Objects.requireNonNull(key);
                                this.email = address;
                            }
                            """)) {
                cases.add(written(type, "return new Child(KEY, ADDRESS);", masked));
            }
        }
        check(temp, cases, true);
    }

    public static Example read(String fields, String operation) {
        String declaration = fields + MASK + SEED + """
                    public static Child make(String password, String email, String status) {
                        ObjectMapper mapper = new ObjectMapper();
                        Gson codec = new Gson();
                        Map<String, String> map = Map.of("password", password, "email", email, "status", status);
                        String text = mapper.writeValueAsString(map);
                        %s
                    }
                }
                """.formatted(operation);
        return new Example(declaration, "Child", FACTORY);
    }

    @Test
    public void externalWritesAreIndependentOfManualSetters(@TempDir Path temp) throws Exception {
        List<Example> cases = new ArrayList<>();
        String dto = FIELD + "public String status;\n";
        for (String fields : List.of(dto, dto.replace("private String password", "@JsonIgnore private String password"),
                "@JsonIgnoreProperties(value = \"password\", allowSetters = true) " + dto,
                "@JsonIncludeProperties({\"password\",\"status\"}) " + dto,
                dto.replace("private String email", "@JsonProperty(access=JsonProperty.Access.READ_ONLY) private String email"))) {
            for (String expression : List.of("mapper.readValue(text, Child.class)",
                    "mapper.treeToValue(mapper.readTree(text), Child.class)",
                    "mapper.readerFor(Child.class).readValue(text)", "mapper.convertValue(map, Child.class)",
                    "mapper.readValue(text, new tools.jackson.core.type.TypeReference<Child>() {})")) {
                cases.add(read(fields, "return " + expression + ";"));
            }
        }
        for (String fields : List.of(dto, dto.replace("private String email", "private transient String email"))) {
            cases.add(read(fields, "return new Gson().fromJson(text, Child.class);"));
            cases.add(read(fields, "return codec.fromJson(codec.toJsonTree(map), Child.class);"));
        }
        check(temp, cases, true);
    }

    @Test
    public void sameNameInOtherPackageDoesNotChangeProtection() {
        String definition = """
                package %s;
                @lombok.Data public class Payload {
                    private String password;
                    private String email;
                    public static String mask(String source) { return "***"; }
                    public static Payload create(String secret, String contact) {
                        Payload result = new Payload();
                        result.setPassword(%s);
                        result.setEmail(%s);
                        return result;
                    }
                }
                """;
        Map<String, String> project = Map.of(
                "left/Payload.java", definition.formatted("left", "mask(secret)", "contact"),
                "right/Payload.java", definition.formatted("right", "secret", "mask(contact)"),
                "app/Audit.java", """
                        package app;
                        import left.Payload;
                        public class Audit {
                            public void show(org.slf4j.Logger log, Payload first, right.Payload second) {
                                log.info("{}", first);
                                log.info("{}", second);
                                log.info("{}", first.getPassword());
                                log.info("{}", second.getPassword());
                                log.info("{}", first.getEmail());
                                log.info("{}", second.getEmail());
                            }
                        }
                        """);
        assertThat(RuleTests.checkProject(new SensitiveDataLoggingRule(), project))
                .extracting(Violation::line).containsExactlyInAnyOrder(6, 8);
        assertThat(RuleTests.checkProject(new PersonalDataLoggingRule(), project))
                .extracting(Violation::line).containsExactlyInAnyOrder(5, 9);
        assertThat(RuleTests.checkProject(new SecretInToStringRule(), project))
                .extracting(Violation::file).containsExactly(Path.of("right/Payload.java"));
    }

    @Test
    public void frameworkInputsReachNestedDtoUnlessExcludedFromInput() {
        String definition = """
                @lombok.Data public class Payload {
                    private String password;
                    public static void setExample(Payload target) { target.setPassword("***"); }
                }
                """;
        String controller = """
                @RestController public class Api {
                    public record Envelope(List<Payload> items) {}
                    public void accept(@RequestBody Envelope input) {}
                }
                """;
        String listener = """
                public class Receiver {
                    @KafkaListener public void accept(Payload input) {}
                }
                """;
        String ignored = "@JsonIgnoreProperties(\"password\") " + definition;
        SecretInToStringRule rule = new SecretInToStringRule();
        assertThat(RuleTests.checkProject(rule, Map.of("Payload.java", definition, "Api.java", controller)))
                .hasSize(1);
        assertThat(RuleTests.checkProject(rule, Map.of("Payload.java", ignored, "Api.java", controller)))
                .isEmpty();
        assertThat(RuleTests.checkProject(rule, Map.of("Payload.java", ignored, "Receiver.java", listener)))
                .hasSize(1);
        assertThat(RuleTests.check(rule, "@ConfigurationProperties " + definition)).hasSize(1);
        assertThat(RuleTests.check(rule, definition + """
                class ObjectMapper {
                    public Payload readValue(String text, Class<Payload> type) { return null; }
                    public Payload get() { return readValue("{}", Payload.class); }
                    public Payload load() { return new ObjectMapper().readValue("{}", Payload.class); }
                }
                """)).isEmpty();
    }

    @Test
    public void jacksonUsesSetterWhileGsonWritesFieldDirectly(@TempDir Path temp) throws Exception {
        String dto = FIELD + """
                public String status;
                public void setPassword(String raw) { this.password = mask(raw); }
                public void setEmail(String raw) { this.email = raw; }
                """;
        List<Example> cases = new ArrayList<>();
        for (String code : List.of(
                "return mapper.readValue(text, Child.class);",
                "Class<Child> dto = Child.class; return mapper.readValue(text, dto);",
                "return mapper.updateValue(new Child(), map);",
                "return mapper.readerForUpdating(new Child()).readValue(text);",
                "tools.jackson.databind.ObjectReader reader = mapper.readerFor(Child.class); return reader.readValue(text);",
                "return mapper.readValue(\"[\" + text + \"]\", new tools.jackson.core.type.TypeReference<List<Child>>() {})"
                        + ".getFirst();",
                "return mapper.readValue(mapper.writeValueAsString(Map.of(\"body\", map)), "
                        + "new tools.jackson.core.type.TypeReference<Box<Child>>() {}).body();",
                "return codec.fromJson(text, new com.google.gson.reflect.TypeToken<Child>() {});",
                "return codec.fromJson(text, new com.google.gson.reflect.TypeToken<Child>() {}.getType());",
                "return codec.fromJson(codec.toJson(Map.of(\"body\", map)), "
                        + "new com.google.gson.reflect.TypeToken<Box<Child>>() {}).body();")) {
            cases.add(read(dto, code));
        }
        check(temp, cases, true);
    }
}
