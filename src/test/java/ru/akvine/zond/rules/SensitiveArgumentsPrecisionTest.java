package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.EmbeddedEmailRule;
import ru.akvine.zond.rules.security.EmbeddedPersonalDataRule;
import ru.akvine.zond.rules.security.HardcodedCredentialsRule;
import ru.akvine.zond.rules.support.privacy.CredentialContracts;
import ru.akvine.zond.rules.support.privacy.PersonalContracts;
import ru.akvine.zond.rules.support.privacy.ReportValues;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class SensitiveArgumentsPrecisionTest {
    private static final EmbeddedPersonalDataRule PERSONAL = new EmbeddedPersonalDataRule();
    private static final EmbeddedEmailRule EMAIL = new EmbeddedEmailRule();
    private static final HardcodedCredentialsRule PASSWORD = new HardcodedCredentialsRule();
    private static final List<Kind> KINDS = List.of(
            new Kind("phone", "20255", "50146", PERSONAL.code()),
            new Kind("birthDate", "2004-02", "-29", PERSONAL.code()),
            new Kind("email", "example.signal", "@app.fabricated", EMAIL.code()),
            new Kind("password", "Marker!", "318X", PASSWORD.code()));

    public record Kind(String name, String prefix, String suffix, String code) {
        public String value() {
            return prefix + suffix;
        }
    }

    public record Route(String declarations, String call) {
        public String source(String name, Kind kind, boolean expose) {
            String input = expose ? "marker" : "external";
            String adjacent = expose ? "external" : "marker";
            return """
                    package probes;
                    import java.util.*;
                    public class %s {
                        public @interface JsonProperty { String value(); }
                        public @interface Param { String value(); }
                        %s
                        public static String run(String external, boolean enabled, int index) {
                            String marker = String.join("", "%s", "%s");
                            return %s;
                        }
                    }
                    """.formatted(name, declarations.replace("ROLE", kind.name()), kind.prefix(), kind.suffix(),
                    call.replace("SOURCE", input).replace("OTHER", adjacent).replace("ROLE", kind.name())
                            .replace("LEFT", "\"" + kind.prefix() + "\"").replace("RIGHT", "\"" + kind.suffix() + "\"")
                            .replace("SAME", expose ? "enabled" : "!enabled").replace("POSITION", expose ? "1" : "0")
                            .replace("FLAG", Boolean.toString(expose)));
        }
    }

    public static List<Route> routes() {
        String declared = "public static String save(String ROLE, String label) { return ROLE; }";
        String gate = "public static String store(String data,boolean take,String other) {"
                + " if (!take) { return other; } String ROLE = data; return ROLE; }";
        return List.of(
                new Route(gate, "store(index != 1 ? marker : external, FLAG ? index != 1 : index == 1, external)"),
                new Route(gate, "store(switch(index) {case 1 -> external; default -> marker;},"
                        + " FLAG ? index != 1 : index == 1, external)"),
                new Route(gate, "store(switch(index) {case 1,2 -> marker; default -> external;},"
                        + " FLAG ? index != 0 : index == 0, external)"),
                new Route(gate, "store(index == 1 && enabled ? marker : external, SAME, external)"),
                new Route(gate + " public static String select(boolean use,String x,String y) {"
                        + " if (use) { return x; } return y; }", "store(select(enabled,marker,external), SAME, external)"),
                new Route(gate, "store(Optional.ofNullable(enabled ? null : external).orElse(marker), SAME, external)"),
                new Route(gate, "store(Objects.requireNonNullElseGet(enabled ? null : external, () -> marker), SAME, external)"),
                new Route(gate, "store(List.of(marker, external).get(enabled ? 0 : 1), SAME, external)"),
                new Route(gate, "store(new String[]{marker,external}[enabled ? 0 : 1], SAME, external)"),
                new Route(declared + " public static String bridge(String a,boolean choose,String b,boolean use) {"
                        + " String h=choose?a:b; if (!use) { return b; } return save(h,b); }",
                        "bridge(marker,enabled,external,SAME)"),
                new Route(declared + " public static String bridge(String a,boolean choose,String b,boolean use) {"
                        + " String h=b; if(choose) { h=a; } if (!use) { return b; } return save(h,b); }",
                        "bridge(marker,enabled,external,SAME)"),
                new Route(declared + " public static String bridge(String a,String b,int i) { String[] cells={b,a};"
                        + " return save(cells[i],b); } public static String route(String a,String b,int i) {"
                        + " return bridge(a,b,i); }", "route(marker,external,POSITION)"),
                new Route(declared + " public static String bridge(String a,String b) {"
                        + " java.util.function.Supplier<String> supplier = () -> a; return save(supplier.get(),b); }",
                        "bridge(SOURCE, OTHER)"),
                new Route("public static String build(String a,String b) { String ROLE=a+b; return ROLE; }",
                        "build(LEFT, FLAG ? RIGHT : external)"),
                new Route("public static String build(String a,String b) { String ROLE=String.join(\"\",a,b); return ROLE; }",
                        "build(FLAG ? LEFT : external, RIGHT)"),
                new Route("public static class Item { public String ROLE; public Item(String a,String b) {"
                        + " this.ROLE=a.concat(b); } }", "new Item(LEFT, FLAG ? RIGHT : external).ROLE"),
                new Route(gate, "store(enabled ? marker : external, SAME, external)"),
                new Route(gate, "store(!enabled ? marker : external, !SAME, external)"),
                new Route(gate, "store(switch(index) { case 1 -> marker; default -> external; }, index == POSITION, external)"),
                new Route(gate + " public static String bridge(String a,boolean hide,String b) { return store(a,!hide,b); }",
                        "bridge(enabled ? marker : external, !SAME, external)"),
                new Route(gate + " public static String bridge(String a,String b,boolean choice, boolean use) {"
                        + " String s=b; if(choice) { s=a; } return store(s,use,b); }", "bridge(marker, external, true, FLAG)"),
                new Route("public static class Item { public String ROLE; public Item(String x,boolean take,String y) {"
                        + " if (take) { this.ROLE=x; } else { this.ROLE=y; } } }",
                        "new Item(enabled ? marker : external, SAME, external).ROLE"),
                new Route(declared + " public static String choose(String x,String y,int i) { String[] values={y,x};"
                        + " return save(values[i],y); }", "choose(marker,external,POSITION)"),
                new Route(declared + " public static String choose(String x,String y,int i) {"
                        + " return save(List.of(y,x).get(i),y); }", "choose(marker,external,POSITION)"),
                new Route(declared + " public static String choose(String a,String b) {"
                        + " return save(Map.of(\"a\",a,\"b\",b).get(\"a\"), b); }", "choose(SOURCE, OTHER)"),
                new Route(declared + " public static String choose(String x,String y) {"
                        + " return save(Optional.ofNullable(x).orElse(y), y); }", "choose(null,SOURCE)"),
                new Route(declared + " public static String choose(String x,String y) {"
                        + " return save(Optional.of(x).orElse(y), y); }", "choose(SOURCE,OTHER)"),
                new Route(declared + " public static String choose(String x,String y) {"
                        + " return save(Objects.requireNonNullElseGet(x, () -> y),y); }", "choose(null,SOURCE)"),
                new Route(declared + " public static String pick(String x,String y,boolean take) {return take?x:y;}"
                        + " public static String choose(String a,String b,boolean take) { return save(pick(a,b,take),b); }",
                        "choose(marker, external, FLAG)"),
                new Route("public record Item(String ROLE, String tag) {}", "new Item(SOURCE, OTHER).ROLE()"),
                new Route("public record Item(String ROLE, String tag) { public Item { ROLE = tag; } }",
                        "new Item(OTHER, SOURCE).ROLE()"),
                new Route("public record Item(String ROLE, String tag) { public Item(String ROLE, String tag) {"
                        + " this.tag = ROLE; this.ROLE = tag; } }", "new Item(OTHER, SOURCE).ROLE()"),
                new Route("public static class Item { public String ROLE; public Item(String ROLE, String x) {"
                        + " ROLE = x; this.ROLE = ROLE; } }", "new Item(OTHER, SOURCE).ROLE"),
                new Route("public static class Item { public String ROLE; public Item(String ROLE, String x) {"
                        + " this.ROLE = x; } }", "new Item(OTHER, SOURCE).ROLE"),
                new Route("public static class Item { public String ROLE; public Item(String a, String b) {"
                        + " this(b, a, false); } public Item(String x, String y, boolean flag) {"
                        + " this.ROLE = Objects.requireNonNull(y); } }", "new Item(SOURCE, OTHER).ROLE"),
                new Route("public static class Item { public String ROLE; public Item(String x,String y,int n) {"
                        + " this.ROLE = y; } public Item(String x,String y,boolean b) { this.ROLE = x; } }",
                        "new Item(SOURCE, OTHER, true).ROLE"),
                new Route("public static class Item { public String ROLE; public Item(String x,String y,boolean pick) {"
                        + " if (pick) { this.ROLE = x; } else { this.ROLE = y; } } }", "new Item(marker, external, FLAG).ROLE"),
                new Route("public static class Item { public String ROLE; public Item(String x,String y) {"
                        + " if (x == null) { throw new IllegalArgumentException(); }"
                        + " this.ROLE = Objects.requireNonNull(x, \"missing\"); } }", "new Item(SOURCE, OTHER).ROLE"),
                new Route("public static class Item { public String text; public Item(String label,String ROLE) {"
                        + " this.text = ROLE; } }", "new Item(OTHER, SOURCE).text"),
                new Route("public record Item(@JsonProperty(\"ROLE\") String data,String tag) {}",
                        "new Item(SOURCE, OTHER).data()"),
                new Route("public static class Item { @JsonProperty(\"ROLE\") public String data;"
                        + " public String apply(String x,String y) { this.data = x; return this.data; } }",
                        "new Item().apply(SOURCE, OTHER)"),
                new Route("@JsonProperty(\"ROLE\") public static String select(String x,String y) { return x; }",
                        "select(SOURCE, OTHER)"),
                new Route("public static String write(@Param(\"ROLE\") String data,String tag) { return data; }",
                        "write(SOURCE, OTHER)"),
                new Route("public static String write(String ROLE,String tag,boolean use) {"
                        + " if (!use) { ROLE = tag; } return ROLE; }", "write(marker, external, FLAG)"),
                new Route(declared + " public static String bridge(String a,String b) { return save(b, a); }",
                        "bridge(OTHER, SOURCE)"),
                new Route(declared + " public static String bridge(String a,String b,boolean take) {"
                        + " String data = b; if (take) { data = a; } return save(data,b); }", "bridge(marker, external, FLAG)"),
                new Route(declared + " public static String bridge(String a,String b,boolean take) {"
                        + " return save(take ? a : b, b); }", "bridge(marker, external, FLAG)"),
                new Route("public static String bridge(String x,String y) { Map<String, String> table = new HashMap<>();"
                        + " table.put(\"ROLE\", x); return table.get(\"ROLE\"); }", "bridge(SOURCE, OTHER)"),
                new Route("public static String store(String ROLE,String other,boolean take) { if (!take) { return other; }"
                        + " return ROLE; } public static String bridge(String a,String b,boolean flag) {"
                        + " return store(b, a, flag); }", "bridge(external, marker, FLAG)"));
    }

    public record Example(Route route, Kind kind, boolean exposed) {
    }

    @Test
    public void checksSelectedArgumentAgainstJavaRuntime(@TempDir Path temp) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        Map<String, Example> examples = new LinkedHashMap<>();
        for (Route route : routes()) {
            for (Kind kind : KINDS) {
                for (boolean exposed : List.of(false, true)) {
                    String name = "Route" + sources.size();
                    sources.put("probes/" + name + ".java", route.source(name, kind, exposed));
                    examples.put(name, new Example(route, kind, exposed));
                }
            }
        }
        ScanContext context = new ScanContext(temp, RuleTests.project(sources), List.of(), List.of());
        Map<String, List<Violation>> byFile = inspect(context).stream()
                .collect(Collectors.groupingBy(item -> item.file().getFileName().toString()));
        try (URLClassLoader loader = RuntimeSamples.compile(temp, sources)) {
            for (Map.Entry<String, Example> entry : examples.entrySet()) {
                String name = entry.getKey();
                Example example = entry.getValue();
                Class<?> sample = loader.loadClass("probes." + name);
                boolean reached = reachesValue(sample, example.kind().value());
                String label = name + " " + example.route() + " " + example.kind().name();
                assertThat(reached).as(label).isEqualTo(example.exposed());
                List<Violation> reports = byFile.getOrDefault(name + ".java", List.of());
                if (reached) {
                    assertThat(reports).as(label).singleElement().satisfies(report -> {
                        assertThat(report.ruleCode()).isEqualTo(example.kind().code());
                        assertThat(report.reportMessage()).doesNotContain(example.kind().value());
                    });
                } else {
                    assertThat(reports).as(label).isEmpty();
                }
            }
        }
    }

    public static boolean reachesValue(Class<?> sample, String marker) throws ReflectiveOperationException {
        for (boolean enabled : List.of(true, false)) {
            for (int index = 0; index < 3; index++) {
                Object returned = sample.getMethod("run", String.class, boolean.class, int.class)
                        .invoke(null, "runtime", enabled, index);
                if (marker.equals(returned)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static List<Violation> inspect(ScanContext context) {
        List<Violation> reports = new ArrayList<>(EMAIL.checkContext(context));
        reports.addAll(PERSONAL.checkContext(context));
        reports.addAll(PASSWORD.checkContext(context));
        return reports;
    }

    @Test
    public void protectsCopiesAcrossFilesBeforeAnySensitiveRuleRuns(@TempDir Path temp) {
        ScanContext context = new ScanContext(temp, RuleTests.project(Map.of(
                "Service.java", """
                        class Service {
                            public void accept(String phone, String raw) {
                                client.setPassword(raw);
                                client.publish(phone);
                            }
                        }
                        """,
                "Entry.java", """
                        class Entry {
                            public void run(Service s) {
                                s.accept("2025550146", "Marker!318X");
                            }
                        }
                        """)), List.of(), List.of());
        ReportValues values = new ReportValues(context);
        String text = "2025550146 Marker!318X Marker!318Y";
        assertThat(values.mask(text)).isEqualTo("[скрыто] [скрыто] Marker!318Y");
        assertThat(CredentialContracts.of(context).toString()).doesNotContain("Marker!318X");
        assertThat(PersonalContracts.of(context).toString()).doesNotContain("2025550146");
    }

    @Test
    public void keepsAnnotatedFieldAndMethodSemanticsWhenJavaNamesAreGeneric(@TempDir Path temp) {
        String source = """
                class Alias {
                    @Column(name="phone") public String data = "2025550146";
                    @JsonProperty("password") public String field;
                    @JsonProperty("clientSecret") public String item() { return "Demo!324X"; }
                    @Email public String contact() { return String.join("", "example.signal", "@app.fabricated"); }
                    public void configure() { this.field = "Marker!318X"; }
                    @Column(name="updated_at") public String ts = "2004-02-29";
                    @JsonProperty("passwordExpiration") public String duration = "PT10M";
                }
                """;
        ScanContext context = new ScanContext(temp, RuleTests.project(Map.of("Alias.java", source)), List.of(), List.of());
        ReportValues mask = new ReportValues(context);
        String raw = "2025550146 Demo!324X example.signal@app.fabricated Marker!318X PT10M";
        assertThat(mask.mask(raw)).isEqualTo("[скрыто] [скрыто] [скрыто] [скрыто] PT10M");
        assertThat(inspect(context)).extracting(Violation::line).containsExactlyInAnyOrder(2, 4, 5, 6);
    }

    @Test
    public void masksOnlyCompleteCompositionsAndHonoursUnreachableArguments(@TempDir Path temp) {
        String source = """
                class Binding {
                    public void run(String supplied, boolean flag) {
                        place("20255", "50146", "Marker!", "318X");
                        place("20255", supplied, "Marker!", supplied);
                        use(flag ? "WrongPath!731" : supplied, !flag);
                    }
                    public void place(String first, String second, String prefix, String suffix) {
                        String phone = first + second;
                        String password = String.format("%s%s", prefix, suffix);
                        recordValues(phone, password);
                    }
                    public void use(String raw, boolean on) {
                        if (on) { client.setPassword(raw); }
                    }
                }
                """;
        ScanContext context = new ScanContext(temp, RuleTests.project(Map.of("Binding.java", source)), List.of(), List.of());
        ReportValues values = new ReportValues(context);
        assertThat(values.mask("2025550146 Marker!318X WrongPath!731")).isEqualTo("[скрыто] [скрыто] WrongPath!731");
        assertThat(inspect(context)).extracting(Violation::line).containsExactly(3, 3);
    }

    @Test
    public void mapsGeneratedConstructorsAndDoesNotInventValuesForAmbiguousOverloads(@TempDir Path temp) {
        String source = """
                @lombok.RequiredArgsConstructor class Contact {
                    public static String kind;
                    public final String label;
                    @JsonAlias({"mobile", "phone"}) public final String data;
                }
                class Pair {
                    public final String phone;
                    public Pair(String text, String other, Integer i) { this.phone = text; }
                    public Pair(String text, String other, Boolean flag) { this.phone = other; }
                }
                class Caller {
                    public void run(String input) {
                        new Contact(input, "2025550146");
                        new Contact("2025550147", input);
                        new Pair(input, "2025550148", unknown());
                    }
                }
                """;
        ScanContext context = new ScanContext(temp, RuleTests.project(Map.of("Caller.java", source)), List.of(), List.of());
        assertThat(inspect(context)).extracting(Violation::line).containsExactly(13);
    }
}
