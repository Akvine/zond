package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;

import static org.assertj.core.api.Assertions.assertThat;

/** Один синтетический исходник сканируется Zond и выполняется с настоящими сериализаторами. */
public class GenericRenderingPrecisionTest {
    public static final String SECRET = "sample-value-alpha";
    public static final String CONTACT = "sample-value-beta";
    private static final String HEADER = """
            import java.util.*;
            import org.slf4j.Logger;
            import com.fasterxml.jackson.annotation.JsonIgnore;
            import tools.jackson.databind.ObjectMapper;
            import com.google.gson.Gson;
            public class DisclosureProbe {
                public record Payload(String password, String email) {}
                public record Hidden(String password, String email) {
                    public String toString() { return "hidden"; }
                }
                public static class Selective {
                    @JsonIgnore public final String password;
                    public final transient String email;
                    public final String status = "public";
                    public Selective(String key, String address) {
                        this.password = key;
                        this.email = address;
                    }
                    public String toString() { return email; }
                }
                public record Box<T>(T body) {}
                public record Pair<L,R>(L first, R second) {}
                public record Rows<T>(Map<String, List<T>> items) {}
                public record Label<T>(String status) {}
                public record Reversed<T,U>(Pair<U,T> data) {}
                public record Link<T>(Link<T> next, T item) {}
            """;

    public record Case(String type, String value, boolean gson) {
        public Case(String type, String value) {
            this(type, value, true);
        }
    }

    public static List<Case> cases() {
        List<Case> result = new ArrayList<>();
        for (String type : List.of("Payload", "Hidden", "Selective")) {
            for (Case sample : List.of(
                    new Case("ITEM", "VALUE"),
                    new Case("List<ITEM>", "List.of(VALUE)"),
                    new Case("Set<ITEM>", "Set.of(VALUE)"),
                    new Case("Collection<ITEM>", "new ArrayList<>(Set.of(VALUE))"),
                    new Case("List<? extends ITEM>", "List.of(VALUE)"),
                    new Case("Map<String, ITEM>", "Map.of(status, VALUE)"),
                    new Case("Map<ITEM, String>", "Map.of(VALUE, status)"),
                    new Case("List<Map<String,Set<ITEM>>>", "List.of(Map.of(status, Set.of(VALUE)))"),
                    new Case("Box<ITEM>", "new Box<>(VALUE)"),
                    new Case("Box<List<ITEM>>", "new Box<>(List.of(VALUE))"),
                    new Case("Box<Box<ITEM>>", "new Box<>(new Box<>(VALUE))"),
                    new Case("Pair<Box<String>, Box<ITEM>>", "new Pair<>(new Box<>(status), new Box<>(VALUE))"),
                    new Case("Reversed<ITEM,String>", "new Reversed<>(new Pair<>(status, VALUE))"),
                    new Case("Rows<ITEM>", "new Rows<>(Map.of(status, List.of(VALUE)))"),
                    new Case("Link<ITEM>", "new Link<>(null, VALUE)"),
                    new Case("Label<ITEM>", "new Label<>(status)"),
                    new Case("ITEM[]", "new ITEM[]{VALUE}"),
                    new Case("List<ITEM[]>", "Collections.singletonList(new ITEM[]{VALUE})"),
                    new Case("Box<ITEM[]>", "new Box<>(new ITEM[]{VALUE})"),
                    new Case("Optional<ITEM>", "Optional.of(VALUE)", false),
                    new Case("Optional<List<ITEM>>", "Optional.of(List.of(VALUE))", false))) {
                result.add(new Case(sample.type().replace("ITEM", type),
                        sample.value().replace("VALUE", "new " + type + "(password, email)")
                                .replace("ITEM", type), sample.gson()));
            }
        }
        return result;
    }

    public static String program(List<Case> cases) {
        StringBuilder text = new StringBuilder(HEADER);
        for (int i = 0; i < cases.size(); i++) {
            Case sample = cases.get(i);
            text.append("    public static ").append(sample.type()).append(" input").append(i)
                    .append("(String password, String email, String status) { return ")
                    .append(sample.value()).append("; }\n")
                    .append("    public static void show").append(i)
                    .append("(Logger log, ObjectMapper json, Gson codec, ").append(sample.type()).append(" value){\n")
                    .append("        log.info(\"{}\", (Object)value);\n")
                    .append("        log.info(\"{}\", json.writeValueAsString(value));\n");
            if (sample.gson()) {
                text.append("        log.info(\"{}\", codec.toJson(value));\n");
            }
            text.append("    }\n");
        }
        return text.append("}\n").toString();
    }

    @Test
    public void nestedGenericFieldsAreCheckedInTheirActualFormat(@TempDir Path temp) throws Exception {
        List<Case> cases = cases();
        String source = program(cases);
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, source, (type, logger) -> {
            ObjectMapper mapper = new ObjectMapper();
            Gson gson = new Gson();
            for (int i = 0; i < cases.size(); i++) {
                Method factory = type.getMethod("input" + i, String.class, String.class, String.class);
                Object input = factory.invoke(null, SECRET, CONTACT, "active");
                Method show = type.getMethod("show" + i, org.slf4j.Logger.class,
                        ObjectMapper.class, Gson.class, factory.getReturnType());
                show.invoke(null, logger, mapper, gson, input);
            }
        }, true, ObjectMapper.class, JsonFactory.class, JsonIgnore.class, Gson.class);
        compare(source, events);
    }

    public static void compare(String source, List<ILoggingEvent> events) {
        compare(source, events, String::contains);
    }

    public static void compare(String source, List<ILoggingEvent> events, BiPredicate<String, String> contains) {
        List<Integer> secret = new ArrayList<>();
        List<Integer> personal = new ArrayList<>();
        int index = 0;
        List<String> lines = source.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).contains("log.info(") && !lines.get(i).contains("emit(log,")) {
                continue;
            }
            String text = events.get(index++).getFormattedMessage();
            if (contains.test(text, SECRET)) {
                secret.add(i + 1);
            }
            if (contains.test(text, CONTACT)) {
                personal.add(i + 1);
            }
        }
        assertThat(events).hasSize(index);
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source))
                .containsExactlyInAnyOrderElementsOf(secret);
        assertThat(RuleTests.lines(new PersonalDataLoggingRule(), source))
                .containsExactlyInAnyOrderElementsOf(personal);
    }

    public static String localProgram(List<Case> cases) {
        StringBuilder text = new StringBuilder(HEADER).append("""
                    public static void run(Logger log, ObjectMapper json, Gson codec,
                                           String password, String email, String status) {
                """);
        for (int i = 0; i < cases.size(); i++) {
            Case sample = cases.get(i);
            String variable = "value" + i;
            text.append("        ").append(sample.type()).append(" ").append(variable)
                    .append(" = ").append(sample.value()).append(";\n");
            for (String expression : List.of(variable, sample.value())) {
                text.append("        log.info(\"{}\", (Object)").append(expression).append(");\n")
                        .append("        log.info(\"{}\", json.writeValueAsString(").append(expression).append("));\n");
                if (sample.gson()) {
                    text.append("        log.info(\"{}\", codec.toJson(").append(expression).append("));\n");
                }
            }
        }
        return text.append("    }\n}\n").toString();
    }

    public static void compareRun(Path temp, String source) throws Exception {
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, source, (type, logger) ->
                type.getMethod("run", org.slf4j.Logger.class, ObjectMapper.class, Gson.class,
                                String.class, String.class, String.class)
                        .invoke(null, logger, new ObjectMapper(), new Gson(), SECRET, CONTACT, "active"),
                true, ObjectMapper.class, JsonFactory.class, JsonIgnore.class, Gson.class);
        compare(source, events);
    }

    @Test
    public void localAndInlineObjectsFollowSerializerAtEveryDepth(@TempDir Path temp) throws Exception {
        compareRun(temp, localProgram(cases()));
    }

    public static String forwardedProgram() {
        StringBuilder text = new StringBuilder(HEADER).append("""
                    public static Object pass(Object src) { return src; }
                    public static <T> T echo(T src) { return src; }
                    public static Object envelope(Object src) { return new Box<>(src); }
                    public static void emit(Logger sink, ObjectMapper json, Object value) {
                        sink.info("{}", json.writeValueAsString(value));
                    }
                    public static <T> void emit(Logger sink, Gson codec, T value) {
                        sink.info("{}", codec.toJson(value));
                    }
                    public static void run(Logger log, ObjectMapper json, Gson codec,
                                           String password, String email, String status) {
                """);
        int index = 0;
        for (String type : List.of("Hidden", "Selective")) {
            for (String shape : List.of("ITEM", "List.of(ITEM)", "Map.of(status, ITEM)", "new Box<>(ITEM)",
                    "new TYPE[]{ITEM}")) {
                String input = shape.replace("TYPE", type).replace("ITEM", "new " + type + "(password, email)");
                String value = "value" + index++;
                text.append("        Object ").append(value).append(" = ").append(input).append(";\n")
                        .append("        emit(log, json, ").append(value).append(");\n")
                        .append("        emit(log, codec, ").append(value).append(");\n")
                        .append("        log.info(\"{}\", json.writeValueAsString(Optional.of(")
                        .append(value).append(")));\n");
                for (String wrapper : List.of("pass(x)", "echo(x)", "envelope(x)", "Objects.requireNonNull(x)",
                        "Optional.of(x).orElse(status)")) {
                    String expression = wrapper.replace("x", value);
                    text.append("        log.info(\"{}\", json.writeValueAsString(").append(expression).append("));\n")
                            .append("        log.info(\"{}\", codec.toJson(").append(expression).append("));\n");
                }
            }
        }
        return text.append("    }\n}\n").toString();
    }

    @Test
    public void erasedArgumentsRetainTheirOwnSourceAndFormat(@TempDir Path temp) throws Exception {
        compareRun(temp, forwardedProgram());
    }
}
