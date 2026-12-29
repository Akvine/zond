package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;

import static ru.akvine.zond.rules.GenericRenderingPrecisionTest.CONTACT;
import static ru.akvine.zond.rules.GenericRenderingPrecisionTest.SECRET;

public class FluentConstructionPrecisionTest {
    private static final String HEADER = """
            import org.slf4j.Logger;
            import com.fasterxml.jackson.annotation.*;
            import tools.jackson.databind.ObjectMapper;
            import com.google.gson.Gson;
            import java.util.*;
            import java.util.stream.*;
            import lombok.*;
            import lombok.experimental.Accessors;
            import lombok.experimental.SuperBuilder;
            public class DisclosureProbe {
                public record Box<T>(T body) {}
                @Data @Accessors(chain=true) public static class Contact {
                    private String password;
                    private String email;
                    private String status;
                    private String detail;
                }
                @Data @Builder public static class Built {
                    private String password;
                    private String email;
                    private String status;
                    private String detail;
                }
                @Data @SuperBuilder public static class Base {
                    private String status;
                }
                @Data @SuperBuilder @ToString(callSuper=true) public static class Child extends Base {
                    private String password;
                    private String email;
                    private String detail;
                }
            """;
    private static final String RUN = """
                public static void run(Logger log, ObjectMapper json, Gson codec,
                                       String password, String email, String status) {
            """;

    public static void check(Path temp, String source) throws Exception {
        List<String> options = List.of("-processorpath", RuntimeLogProbe.location(lombok.Data.class), "-proc:full");
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, source, (type, logger) ->
                type.getMethod("run", org.slf4j.Logger.class, ObjectMapper.class, Gson.class,
                                String.class, String.class, String.class)
                        .invoke(null, logger, new ObjectMapper(), new Gson(), SECRET, CONTACT, "active"),
                true, options, ObjectMapper.class, JsonFactory.class, JsonIgnore.class, Gson.class, lombok.Data.class);
        GenericRenderingPrecisionTest.compare(source, events);
    }

    public static void display(StringBuilder text, String value) {
        text.append("        log.info(\"{}\", ").append(value).append(");\n")
                .append("        log.info(\"{}\", json.writeValueAsString(").append(value).append("));\n")
                .append("        log.info(\"{}\", codec.toJson(").append(value).append("));\n");
    }

    @Test
    public void projectionsFollowSelectedWritesAndLaterOverrides(@TempDir Path temp) throws Exception {
        StringBuilder text = new StringBuilder(HEADER).append(RUN);
        int sequence = 0;
        for (String type : List.of("Built", "Child", "Contact")) {
            for (String operations : List.of("", ".password(null)", ".password(password)", ".email(email)",
                    ".email(email).password(password)", ".email(email).email(null)",
                    ".password(null).password(password)", ".detail(password)", ".detail(email)", ".detail(status)")) {
                String choice = type + ".builder().status(status)" + operations + ".build()";
                if (type.equals("Contact")) {
                    choice = "new Contact().setStatus(status)" + operations.replace(".password(", ".setPassword(")
                            .replace(".email(", ".setEmail(").replace(".detail(", ".setDetail(");
                }
                String name = "row" + sequence++;
                text.append("        ").append(type).append(" ").append(name).append(" = ").append(choice).append(";\n");
                display(text, name);
                display(text, choice);
                display(text, "List.of(" + choice + ")");
                display(text, "new Box<>(" + choice + ")");
                display(text, name + ".getEmail()");
                text.append("        ").append(name).append(".setPassword(null);\n");
                display(text, name);
                text.append("        ").append(name).append(".setEmail(email);\n");
                display(text, name);
            }
        }
        check(temp, text.append("    }\n}\n").toString());
    }

    public static String mappingProgram() {
        StringBuilder text = new StringBuilder(HEADER).append("""
                    public record InputA(String password, String email, String status) {}
                    public record InputB(String password, String email, String status) {}
                    @Data @SuperBuilder public static class Result extends Base {
                        private List<Contact> contacts;
                    }
                    @Data @AllArgsConstructor public static class FeedA { private List<InputA> items; }
                    @Data @AllArgsConstructor public static class FeedB { private List<InputB> items; }
                    public static class Mapper {
                        public Contact convert(InputA item) {
                            return new Contact().setStatus(item.status()).setEmail(item.email());
                        }
                        public Contact convert(InputB item) {
                            return new Contact().setStatus(item.status());
                        }
                        public static Contact transform(InputA item) {
                            return new Contact().setPassword(item.password());
                        }
                        public static Contact transform(InputB item) {
                            return new Contact().setStatus(item.status());
                        }
                """);
        StringBuilder body = new StringBuilder(RUN);
        int sequence = 0;
        for (String projection : List.of("map(this::convert).toList()",
                "map(this::convert).collect(Collectors.toList())",
                "filter(Objects::nonNull).map(this::convert).distinct().toList()",
                "map(item -> convert(item)).toList()", "map(this::convert).filter(Objects::nonNull).toList()",
                "map(Mapper::transform).toList()")) {
            for (String shape : List.of("List", "Result", "Feed", "Box")) {
                String type = switch (shape) {
                    case "List" -> "List<Contact>";
                    case "Box" -> "Box<List<Contact>>";
                    default -> "Result";
                };
                String wrapper = switch (shape) {
                    case "List" -> "rows";
                    case "Box" -> "new Box<>(rows)";
                    default -> "Result.builder().contacts(rows).status(\"ok\").build()";
                };
                String name = "collect" + sequence++;
                for (String variant : List.of("A", "B")) {
                    String input = "List.of(new Input" + variant + "(password, email, status))";
                    String argument = "List<Input" + variant + "> items";
                    String source = "items";
                    if (shape.equals("Feed")) {
                        argument = "Feed" + variant + " feed";
                        input = "new Feed" + variant + "(" + input + ")";
                        source = "feed.getItems()";
                    }
                    text.append("        public ").append(type).append(" ").append(name)
                            .append(shape.equals("Feed") ? "" : variant).append("(")
                            .append(argument).append(") {\n")
                            .append("            List<Contact> rows = ").append(source).append(".stream().")
                            .append(projection).append(";\n")
                            .append("            return ").append(wrapper).append(";\n        }\n");
                    String local = "value" + sequence + variant;
                    body.append("        ").append(type).append(" ").append(local).append(" = new Mapper().")
                            .append(name).append(shape.equals("Feed") ? "" : variant).append("(").append(input).append(");\n");
                    display(body, local);
                }
            }
        }
        return text.append("    }\n").append(body).append("    }\n}\n").toString();
    }

    @Test
    public void overloadedStreamConvertersPublishDifferentPartsOfTheSameModel(@TempDir Path temp) throws Exception {
        check(temp, mappingProgram());
    }

    @Test
    public void savedBuilderAliasesAndCopiesKeepTheirOwnWrites(@TempDir Path temp) throws Exception {
        StringBuilder text = new StringBuilder(HEADER.replace("@Data @Builder public", "@Data @Builder(toBuilder=true) public"));
        text.append("""
                    @Data @Builder(setterPrefix="with", builderMethodName="create", buildMethodName="done")
                    public static class Custom {
                        private String status;
                        private String email;
                    }
                    @Data @Accessors(fluent=true)
                    public static class Fluent {
                        private String status;
                        private String password;
                        private String email;
                        private String detail;
                    }
                """).append(RUN);
        text.append("        Built.BuiltBuilder draft = Built.builder().status(status);\n")
                .append("        Built.BuiltBuilder alias = draft;\n");
        int sequence = 0;
        for (String action : List.of("draft.status(status)", "draft.password(password)", "alias.password(null)",
                "alias.status(status).email(email)", "draft.email(null)", "alias.detail(password)", "draft.detail(null)")) {
            String name = "row" + sequence++;
            text.append("        ").append(action).append(";\n")
                    .append("        Built ").append(name).append(" = draft.build();\n");
            display(text, name);
        }
        display(text, "row1");
        display(text, "row2");
        display(text, "row1.toBuilder().password(null).build()");
        display(text, "row1.toBuilder().email(email).build()");
        display(text, "row2.toBuilder().password(password).build()");
        text.append("        row1.setPassword(null);\n");
        display(text, "row1.toBuilder().build()");
        text.append("        row2.setEmail(email);\n");
        display(text, "row2.toBuilder().build()");
        display(text, "Custom.create().withStatus(status).done()");
        display(text, "Custom.create().withStatus(status).withEmail(email).done()");
        text.append("        Fluent input = new Fluent();\n");
        for (String update : List.of("input.status(status)", "input.password(password)", "input.password(null)",
                "input.email(email)", "input.status(status).email(null)", "input.detail(password)", "input.detail(status)")) {
            text.append("        ").append(update).append(";\n");
            text.append("        log.info(\"{}\", input);\n")
                    .append("        log.info(\"{}\", codec.toJson(input));\n");
            display(text, "input.email()");
        }
        check(temp, text.append("    }\n}\n").toString());
    }

    public static String observedProgram(List<String> storage) {
        StringBuilder text = new StringBuilder(HEADER).append("""
                    @Data @Builder public static class Shell { private Contact part; }
                """).append(RUN);
        int sequence = 0;
        for (String expression : storage) {
            for (String initial : List.of("null", "password")) {
                String id = "item" + sequence++;
                String result = "row" + sequence++;
                String alias = "alias" + sequence++;
                text.append("        Contact ").append(id).append(" = new Contact().setStatus(status).setPassword(")
                        .append(initial).append(");\n")
                        .append("        Contact ").append(alias).append(" = ").append(id).append(";\n")
                        .append("        ").append(expression.replace("ITEM", id).replace("ROW", result)).append("\n");
                display(text, result);
                text.append("        ").append(alias).append(".setPassword(null);\n")
                        .append("        ").append(id).append(".setEmail(email);\n");
                display(text, result);
                text.append("        ").append(alias).append(".setEmail(null);\n")
                        .append("        ").append(id).append(".setDetail(password);\n");
                display(text, result);
            }
        }
        return text.append("    }\n}\n").toString();
    }

    @Test
    public void retainedObjectsAreReadWhenActuallyPrinted(@TempDir Path temp) throws Exception {
        check(temp, observedProgram(List.of(
                "List<Contact> ROW = List.of(ITEM);",
                "Contact[] ROW = new Contact[]{ITEM};",
                "Box<Contact> ROW = new Box<>(ITEM);",
                "Map<String,Contact> ROW = Map.of(status, ITEM);",
                "List<Contact> ROW = new ArrayList<>(); ROW.add(ITEM);",
                "Map<String,Contact> ROW = new HashMap<>(); ROW.put(status, ITEM);",
                "List<Box<Contact>> ROW = List.of(new Box<>(ITEM));",
                "Box<List<Contact>> ROW = new Box<>(List.of(ITEM));",
                "Shell ROW = Shell.builder().part(ITEM).build();",
                "Box<Contact> ROWCopy = new Box<>(ITEM); Box<Box<Contact>> ROW = new Box<>(ROWCopy);")));
    }

    @Test
    public void scalarReadsAndSerializedSnapshotsKeepTheirEarlierValues(@TempDir Path temp) throws Exception {
        check(temp, observedProgram(List.of(
                "String ROW = ITEM.getPassword();",
                "String ROW = ITEM.toString();",
                "String ROW = \"id=\" + ITEM;",
                "String ROW = String.format(\"%s\", ITEM);",
                "String ROW = json.writeValueAsString(ITEM);",
                "String ROW = codec.toJson(ITEM);",
                "StringBuilder ROWDraft = new StringBuilder(); ROWDraft.append(ITEM); String ROW = ROWDraft.toString();",
                "Box<String> ROW = new Box<>(ITEM.getPassword());",
                "Box<String> ROW = new Box<>(ITEM.toString());",
                "String[] ROW = new String[]{ITEM.getPassword()};",
                "Box<String> ROW = new Box<>(json.writeValueAsString(ITEM));")));
    }
}
