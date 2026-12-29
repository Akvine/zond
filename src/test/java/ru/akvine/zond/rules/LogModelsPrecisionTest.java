package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.annotation.JsonIgnore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.security.LogInjectionRule;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class LogModelsPrecisionTest {
    private static final String MODELS = """
            import org.slf4j.Logger;
            import lombok.*;
            import java.util.*;
            import com.fasterxml.jackson.annotation.JsonIgnore;
            public class DisclosureProbe {
                public @interface RequestBody {}
                public record Raw(String text) {}
                public record Redacted(String text) {
                    public String toString() { return "hidden"; }
                }
                public record Clean(String text) {
                    public String toString() { return text.replaceAll("\\\\R"," "); }
                }
                public record Partial(String text) {
                    public String toString() { return text.replaceAll("\\\\r"," "); }
                }
                public record Component(String text) {
                    public String text() { return text.replaceAll("\\\\R"," "); }
                }
                public record Id(UUID value, long number, boolean active) {}
                public record Box<T>(T value) {}
                public record ArrayBox(String[] text) {}
                @Data public static final class ArrayModel { private final String[] text; }
                @Data public static final class Excluded { @ToString.Exclude public final String text; }
                @Data public static final class Ignored { @JsonIgnore public final String text; }
                @Data public static final class Normalized {
                    private final String text;
                    public String getText() { return text.replaceAll("\\\\R"," "); }
                }
                @ToString(doNotUseGetters=true) @RequiredArgsConstructor public static final class Direct {
                    private final String text;
                    public String getText() { return "hidden"; }
                }
                @ToString @RequiredArgsConstructor public static class Parent { public final String text; }
                @ToString(callSuper=true) public static final class Shows extends Parent {
                    public Shows(String text) { super(text); }
                }
                @ToString(callSuper=false) public static final class Hides extends Parent {
                    public Hides(String text) { super(text); }
                }
                public static final class DirectAccess {
                    public final String text;
                    public final String state = "ready";
                    public DirectAccess(String text) { this.text=text; }
                    public String getHeader() { return text; }
                    public String getRequestURI() { return text; }
                    public String getQueryString() { return text; }
                    public String getText() { return "ready"; }
                }
            """;

    public record Case(String type, String input, String expression) {
    }

    public static void compare(Path temp, List<Case> cases) throws Exception {
        StringBuilder source = new StringBuilder(MODELS);
        StringBuilder run = new StringBuilder("    public static void run(Logger log,String raw) {\n");
        int index = 0;
        for (Case sample : cases) {
            String name = "report" + index++;
            run.append("        ").append(name).append("(log,").append(sample.input()).append(");\n");
            source.append("    public static void ").append(name).append("(Logger log,@RequestBody ")
                    .append(sample.type()).append(" body){\n");
            for (String sink : List.of("log.info(\"{}\", VALUE);", "log.info(\"{}\", VALUE.toString());",
                    "log.info(\"{}\",String.valueOf(VALUE));", "log.atInfo().addKeyValue(\"entry\",VALUE).log(\"event\");",
                    "String text=\"event \"+VALUE; log.info(\"{}\",text);", "Object value=VALUE; log.info(\"{}\",value);")) {
                source.append("        ").append(sink.replace("VALUE", sample.expression())).append("\n");
            }
            source.append("    }\n");
        }
        String program = source.append(run).append("    }\n}\n").toString();
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, program, (type, logger) -> {
            Method method = type.getMethod("run", org.slf4j.Logger.class, String.class);
            method.invoke(null, logger, "a\rb\nc");
        }, true, List.of("-processorpath", RuntimeLogProbe.location(lombok.Data.class), "-proc:full"),
                JsonIgnore.class, lombok.Data.class);
        List<Integer> expected = new ArrayList<>();
        List<String> lines = program.lines().toList();
        int event = 0;
        for (int line = 0; line < lines.size(); line++) {
            if (lines.get(line).contains("log.") && MultilineLogPrecisionTest.multiline(events.get(event++))) {
                expected.add(line + 1);
            }
        }
        assertThat(events).hasSize(event);
        assertThat(expected).isNotEmpty().hasSizeLessThan(event);
        assertThat(RuleTests.lines(new LogInjectionRule(), program)).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    public void actualToStringOfRecordsLombokAndNestedContainersControlsTheResult(@TempDir Path temp) throws Exception {
        List<Case> cases = new ArrayList<>();
        for (String type : List.of("Raw", "Redacted", "Clean", "Partial", "Component", "Excluded", "Ignored",
                "Normalized", "Direct", "Shows", "Hides", "DirectAccess")) {
            cases.add(new Case(type, "new " + type + "(raw)", "body"));
        }
        cases.add(new Case("Id", "new Id(new UUID(0,raw.length()),raw.length(),false)", "body"));
        cases.add(new Case("ArrayBox", "new ArrayBox(new String[]{raw})", "body"));
        cases.add(new Case("ArrayModel", "new ArrayModel(new String[]{raw})", "body"));
        for (String type : List.of("Raw", "Redacted")) {
            String value = "new " + type + "(raw)";
            cases.add(new Case("Box<List<" + type + ">>", "new Box<>(List.of(" + value + "))", "body"));
            cases.add(new Case("Box<" + type + ">", "new Box<>(" + value + ")", "body.value()"));
            cases.add(new Case("Map<Long," + type + ">", "Map.of(1L," + value + ")", "body.get(1L)"));
            cases.add(new Case("List<" + type + ">", "List.of(" + value + ")", "body.get(0)"));
        }
        cases.add(new Case("List<UUID>", "List.of(new UUID(0,raw.length()))", "body"));
        cases.add(new Case("List<String>", "List.of(raw)", "body"));
        cases.add(new Case("Map<String,Long>", "Map.of(raw,1L)", "body"));
        compare(temp, cases);
    }

    @Test
    public void readingAMemberIsDifferentFromPrintingTheOwnerOrReadingServletMetadata(@TempDir Path temp) throws Exception {
        List<Case> cases = new ArrayList<>();
        for (String field : List.of("text", "state", "getText()", "getHeader()", "getRequestURI()", "getQueryString()")) {
            cases.add(new Case("DirectAccess", "new DirectAccess(raw)", "body." + field));
        }
        cases.add(new Case("Redacted", "new Redacted(raw)", "body.text()"));
        cases.add(new Case("Component", "new Component(raw)", "body.text()"));
        cases.add(new Case("Excluded", "new Excluded(raw)", "body.text"));
        cases.add(new Case("Excluded", "new Excluded(raw)", "body.getText()"));
        cases.add(new Case("Normalized", "new Normalized(raw)", "body.getText()"));
        cases.add(new Case("Direct", "new Direct(raw)", "body.getText()"));
        compare(temp, cases);
    }
}
