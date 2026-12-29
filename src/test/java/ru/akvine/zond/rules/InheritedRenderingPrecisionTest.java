package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static ru.akvine.zond.rules.GenericRenderingPrecisionTest.CONTACT;
import static ru.akvine.zond.rules.GenericRenderingPrecisionTest.SECRET;

/** Сверяет правила с методами, которые действительно сгенерировал Lombok, и виртуальной диспетчеризацией JVM. */
public class InheritedRenderingPrecisionTest {
    private static final String HEADER = """
            import org.slf4j.Logger;
            import com.fasterxml.jackson.annotation.*;
            import tools.jackson.databind.ObjectMapper;
            import com.google.gson.Gson;
            import java.util.*;
            import lombok.*;
            import lombok.experimental.Accessors;
            public class DisclosureProbe {
                public record Box<T>(T body) {}
            """;

    public record Example(String definition, String type, String instance) {
        public Example(String definition) {
            this(definition, "Child", "new Child(status, password, email)");
        }

        public String numbered(String source, int index) {
            return source.replace("Child", "Child" + index).replace("Parent", "Parent" + index);
        }
    }

    public static String program(List<Example> cases) {
        StringBuilder text = new StringBuilder(HEADER);
        for (int i = 0; i < cases.size(); i++) {
            Example sample = cases.get(i);
            String type = sample.numbered(sample.type(), i);
            text.append(sample.numbered(sample.definition(), i))
                    .append("\n    public static ").append(type).append(" input").append(i)
                    .append("(String password, String email, String status) { return ")
                    .append(sample.numbered(sample.instance(), i)).append("; }\n")
                    .append("    public static void show").append(i)
                    .append("(Logger log, ObjectMapper json, Gson codec, ").append(type).append(" value){\n")
                    .append("        log.info(\"{}\", value);\n")
                    .append("        log.info(\"{}\", json.writeValueAsString(value));\n")
                    .append("        log.info(\"{}\", codec.toJson(value));\n")
                    .append("        log.info(\"{}\", List.of(value));\n")
                    .append("        log.info(\"{}\", json.writeValueAsString(new Box<>(value)));\n")
                    .append("    }\n");
        }
        return text.append("}\n").toString();
    }

    public static void check(Path temp, List<Example> examples, boolean lombok) throws Exception {
        String source = program(examples);
        List<String> processing = lombok
                ? List.of("-processorpath", RuntimeLogProbe.location(lombok.Data.class), "-proc:full")
                : List.of("-proc:none");
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, source, (type, logger) -> {
            ObjectMapper mapper = new ObjectMapper();
            Gson gson = new Gson();
            for (int i = 0; i < examples.size(); i++) {
                Method factory = type.getMethod("input" + i, String.class, String.class, String.class);
                Object input = factory.invoke(null, SECRET, CONTACT, "active");
                Method show = type.getMethod("show" + i, org.slf4j.Logger.class,
                        ObjectMapper.class, Gson.class, factory.getReturnType());
                show.invoke(null, logger, mapper, gson, input);
            }
        }, true, processing, ObjectMapper.class, JsonFactory.class, JsonIgnore.class, Gson.class, lombok.Data.class);
        GenericRenderingPrecisionTest.compare(source, events);
    }

    public static Example inherited(String baseAnnotation, String baseMethods, String annotation, String methods) {
        return new Example("""
                    %s public static class Parent {
                        public String status;
                        protected String password;
                        protected String email;
                        public Parent(String text, String key, String address) {
                            this.status = text;
                            this.password = key;
                            this.email = address;
                        }
                        %s
                    }
                    %s public static class Child extends Parent {
                        public Child(String text, String key, String address) {
                            super(text, key, address);
                        }
                        %s
                    }
                """.formatted(baseAnnotation, baseMethods, annotation, methods));
    }

    @Test
    public void dispatchUsesMostSpecificGetterAndRespectsSuper(@TempDir Path temp) throws Exception {
        String base = """
                public String getPassword() { return password; }
                public String getEmail() { return email; }
                public String toString() { return getPassword() + getEmail(); }
                """;
        List<Example> examples = new ArrayList<>();
        for (String expression : List.of("password", "this.email", "super.password", "super.toString()",
                "status + super.toString()", "status + super.hashCode()", "getEmail()", "status")) {
            examples.add(inherited("", base, "", "public String toString() { return " + expression + "; }"));
        }
        for (String override : List.of("", "public String getPassword() { return status; }",
                "public String getEmail() { return super.getEmail(); }",
                "@JsonIgnore public String getEmail() { return super.getEmail(); }")) {
            examples.add(inherited("", base, "", override));
        }
        examples.add(inherited("", base, "@JsonIgnoreProperties(\"password\")", ""));
        examples.add(inherited("", base, "@JsonIgnoreProperties(value=\"password\", allowGetters=true)", ""));
        examples.add(inherited("", "", "", "@JsonGetter(\"contact\") public String note() { return email; }"));
        examples.add(inherited("", "@JsonGetter(\"key\") public String note() { return password; }", "", ""));
        check(temp, examples, false);
    }

    public static Example model(String annotations, String attributes, String methods) {
        return new Example("""
                    %s public static class Child {
                        public final String status;
                        %s private final String password;
                        @ToString.Exclude private final String email;
                        public Child(String text, String key, String address) {
                            this.status = text;
                            this.password = key;
                            this.email = address;
                        }
                        %s
                    }
                """.formatted(annotations, attributes, methods));
    }

    @Test
    public void generatedMethodsRespectVisibilityAndAnnotations(@TempDir Path temp) throws Exception {
        List<Example> examples = new ArrayList<>();
        for (String access : List.of("NONE", "PRIVATE", "PACKAGE", "PROTECTED", "PUBLIC")) {
            String getter = "@Getter(AccessLevel." + access + ")";
            examples.add(model("@ToString " + getter, "", ""));
            examples.add(model("@Data", getter, ""));
        }
        for (String annotation : List.of("@JsonIgnore", "@Accessors(fluent=true)", "@ToString.Exclude",
                "@Getter(onMethod_={@JsonIgnore})",
                "@Getter(onMethod_={@JsonProperty(access=JsonProperty.Access.WRITE_ONLY)})", "transient")) {
            examples.add(model("@Data", annotation, ""));
        }
        examples.add(model("@Data @Accessors(fluent=true)", "", ""));
        examples.add(model("@Data", "", "public String getPassword() { return status; }"));
        examples.add(model("@Data @ToString(doNotUseGetters=true)", "",
                "public String getPassword() { return status; }"));
        examples.add(model("@ToString", "", """
                @ToString.Include(name="password") public String hide() { return status; }
                """));
        for (String value : List.of("status", "password")) {
            examples.add(model("@ToString(onlyExplicitlyIncluded=true)", "",
                    "@ToString.Include public String view() { return " + value + "; }"));
        }
        for (String annotations : List.of("", "@ToString(callSuper=true)", "@ToString(callSuper=false)")) {
            examples.add(inherited("@Data", "", annotations, "public String getPassword() { return status; }"));
            examples.add(inherited("@Data", "", annotations, "public String getEmail() { return super.getEmail(); }"));
        }
        check(temp, examples, true);
    }
}
