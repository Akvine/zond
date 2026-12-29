package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.security.LogInjectionRule;
import ru.akvine.zond.rules.support.LineBreakPattern;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

public class MultilineLogPrecisionTest {
    private static final List<String> INPUTS = List.of("a\nb", "a\rb", "a\r\nb\rc\nd\n", "a\nb\nc", "plain",
            "x".repeat(90) + "\ny\rz");
    private static final String HEADER = """
            import java.util.*;
            import java.util.regex.*;
            import java.util.stream.*;
            import java.net.*;
            import java.nio.charset.StandardCharsets;
            import tools.jackson.databind.ObjectMapper;
            import com.google.gson.Gson;
            import org.slf4j.Logger;
            public class DisclosureProbe {
                public @interface RequestParam {}
                public static final Pattern BREAKS = Pattern.compile("\\\\R");
                public static void run(Logger log, @RequestParam String raw) throws Exception {
            """;

    public static boolean multiline(ILoggingEvent event) {
        return LineBreakPattern.present(event.getFormattedMessage()) != 0
                || event.getKeyValuePairs() != null && event.getKeyValuePairs().stream()
                .anyMatch(field -> LineBreakPattern.present(String.valueOf(field.value)) != 0);
    }

    /** Каждый оператор создаёт ровно одно событие на образец и занимает одну строку исходника. */
    public static void compare(Path temp, List<String> operations) throws Exception {
        String source = HEADER + String.join("\n", operations) + "\n    }\n}\n";
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, source, (type, logger) -> {
            Method run = type.getMethod("run", org.slf4j.Logger.class, String.class);
            for (String input : INPUTS) {
                run.invoke(null, logger, input);
            }
        }, true, ObjectMapper.class, JsonFactory.class, JsonIgnore.class, Gson.class);
        assertThat(events).hasSize(INPUTS.size() * operations.size());
        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < operations.size(); i++) {
            for (int event = i; event < events.size(); event += operations.size()) {
                if (multiline(events.get(event))) {
                    expected.add((int) HEADER.lines().count() + 1 + i);
                    break;
                }
            }
        }
        assertThat(expected).isNotEmpty().hasSizeLessThan(operations.size());
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactlyInAnyOrderElementsOf(expected);
    }

    public static void emit(List<String> operations, String value) {
        operations.add("log.info(\"value {}\", " + value + ");");
        operations.add("{ String result=" + value + "; log.atInfo().addKeyValue(\"entry\",result).log(\"event\"); }");
    }

    @Test
    public void actualMatcherAndReplacementControlTheEmittedString(@TempDir Path temp) throws Exception {
        List<String> operations = new ArrayList<>();
        for (String pattern : List.of("\\R", "\\r", "\\n|\\r", "(?:\\r\\n|\\r|\\n)+", "[\\x00-\\x1F]",
                "[\\u0000-\\u000A]", "[\\r\\n&&\\s]", "[\\r\\n&&[^\\n]]", "[\\r\\n]{2,6}", "[\\r\\n]{1,6}",
                "[\\r\\n]+?", "\\R++", "[^\\p{L}\\p{N}._-]", "[^\\p{L}\\s]", "[^\\x20-\\x7E]", "[^\\x00-\\x7E]",
                "\\p{C}", "(?i)[\\r\\n]", "\\r?\\n")) {
            String literal = "\"" + pattern.replace("\\", "\\\\") + "\"";
            emit(operations, "raw.replaceAll(" + literal + ", \" \")");
            emit(operations, "Pattern.compile(" + literal + ").matcher(raw).replaceAll(\" \")");
        }
        for (String value : List.of("BREAKS.matcher(raw).replaceAll(\"_\")", "BREAKS.matcher(raw).replaceFirst(\"-\")",
                "BREAKS.matcher(raw).replaceAll(\"$0\")", "BREAKS.matcher(raw).replaceAll(Matcher.quoteReplacement(\"$0\"))",
                "BREAKS.matcher(raw).replaceAll(m -> m.group())", "BREAKS.matcher(raw).replaceAll(m -> \"_\")",
                "Pattern.compile(\"\\\\R\",Pattern.LITERAL | Pattern.DOTALL).matcher(raw).replaceAll(\" \")",
                "Pattern.compile(\"\\\\R\",Pattern.DOTALL).matcher(raw).replaceAll(\" \")",
                "raw.replaceAll(Pattern.quote(\"\\n\"), \"_\").replaceAll(Pattern.quote(\"\\r\"), \"_\")",
                "Pattern.compile(\"\\\\r\").matcher(raw).replaceAll(\"_\").replace('\\n',' ')",
                "Pattern.compile(\"\\\\n\").matcher(raw).replaceAll(\"_\").replace('\\n',' ')")) {
            emit(operations, value);
        }
        operations.add("{ Matcher m=BREAKS.matcher(raw); log.info(\"{}\",m.replaceAll(\"-\")); }");
        operations.add("{ Matcher m=BREAKS.matcher(raw); m.usePattern(Pattern.compile(\"x\")); log.info(\"{}\",m.replaceAll(\"-\")); }");
        compare(temp, operations);
    }

    @Test
    public void guaranteesAreConservativeForEmptyMatchesAlternationAndQuantifiers() {
        for (String atom : List.of("\\R", "[\\r\\n]", "\\s", "[^a-z\\s]", "[\\p{Cntrl}]", "[\\r&&\\n]",
                "[^\\x20-\\x7e]", "(\\r|\\n)", "(x*|\\R)", "(\\r\\n|\\n|\\r)", "\\d", ".", "[\\n]")) {
            for (String repeat : List.of("", "*", "?", "+", "++", "*?", "+?", "{1,4}", "{0,1}?", "{2,4}", "{0}")) {
                String pattern = atom + repeat;
                Pattern compiled = Pattern.compile(pattern);
                int removed = LineBreakPattern.removedBy(pattern);
                int excluded = LineBreakPattern.excludedByFullMatch(pattern);
                // Короткого входа достаточно для проверки алфавита. Вложенные квантификаторы
                // в эталонном движке JDK могут потребовать перебора разбиений длинной строки.
                for (String input : List.of("\n", "\r", "\r\n", "a\nb", "x\r\n", "xx\rx", "\n\r\n", "plain")) {
                    String result = compiled.matcher(input).replaceAll("_");
                    assertThat(removed & LineBreakPattern.present(result)).as(pattern).isZero();
                    if (compiled.matcher(input).matches()) {
                        assertThat(excluded & LineBreakPattern.present(input)).as(pattern).isZero();
                    }
                }
            }
        }
        assertThat(LineBreakPattern.removedBy("(".repeat(80) + "\\R" + ")".repeat(80))).isZero();
        assertThat(LineBreakPattern.removedBy("\\R".repeat(500))).isZero();
    }

    @Test
    public void textAndBinaryRoundTripsAndDelimitersAreComparedWithTheRealCodecs(@TempDir Path temp) throws Exception {
        List<String> operations = new ArrayList<>();
        String bytes = "raw.getBytes(StandardCharsets.UTF_8)";
        for (String encoder : List.of("Base64.getEncoder()", "Base64.getUrlEncoder()", "Base64.getMimeEncoder()",
                "Base64.getEncoder().withoutPadding()", "Base64.getMimeEncoder().withoutPadding()",
                "Base64.getMimeEncoder(4,new byte[]{32})", "Base64.getMimeEncoder(4,new byte[]{10})",
                "Base64.getMimeEncoder(0,new byte[]{13})")) {
            emit(operations, encoder + ".encodeToString(" + bytes + ")");
            emit(operations, "new String(" + encoder + ".encode(" + bytes + "), StandardCharsets.UTF_8)");
            operations.add("{ Base64.Encoder codec=" + encoder + "; log.info(\"{}\", codec.encodeToString(" + bytes + ")); }");
        }
        for (String format : List.of("of()", "ofDelimiter(raw)", "ofDelimiter(\":\")", "of().withPrefix(raw)",
                "of().withUpperCase().withSuffix(raw)", "of().withPrefix(raw).withPrefix(\"x\")")) {
            emit(operations, "HexFormat." + format + ".formatHex(" + bytes + ")");
        }
        for (String expression : List.of(
                "Arrays.toString(" + bytes + ")", "java.nio.ByteBuffer.wrap(" + bytes + ").toString()",
                "java.nio.CharBuffer.wrap(raw).toString()", "StandardCharsets.UTF_8.encode(raw).toString()",
                "StandardCharsets.UTF_8.decode(StandardCharsets.UTF_8.encode(raw)).toString()",
                "new String(HexFormat.of().parseHex(HexFormat.of().formatHex(" + bytes + ")), StandardCharsets.UTF_8)",
                "new String(Base64.getDecoder().decode(Base64.getEncoder().encodeToString(" + bytes + ")), StandardCharsets.UTF_8)",
                "URLEncoder.encode(raw, StandardCharsets.UTF_8)",
                "URLDecoder.decode(URLEncoder.encode(raw, StandardCharsets.UTF_8), StandardCharsets.UTF_8)",
                "new Gson().toJson(raw)", "new Gson().toJsonTree(raw).getAsString()",
                "new Gson().fromJson(new Gson().toJson(raw),String.class)",
                "new ObjectMapper().writeValueAsString(raw)", "new ObjectMapper().valueToTree(raw).asString()",
                "new ObjectMapper().readValue(new ObjectMapper().writeValueAsString(raw),String.class)")) {
            emit(operations, expression);
        }
        for (String field : List.of("label", "value")) {
            operations.add("{ ObjectMapper mapper=new ObjectMapper(); String text=mapper.writeValueAsString("
                    + "Map.of(\"value\",raw,\"label\",\"ok\")); log.info(\"{}\",mapper.readTree(text).get(\""
                    + field + "\").asString()); }");
        }
        operations.add("{ Base64.Encoder codec=Base64.getMimeEncoder(); codec=Base64.getEncoder();"
                + " log.info(\"{}\",codec.encodeToString(" + bytes + ")); }");
        operations.add("{ Base64.Encoder codec=Base64.getEncoder(); codec=Base64.getMimeEncoder();"
                + " log.info(\"{}\",codec.encodeToString(" + bytes + ")); }");
        compare(temp, operations);
    }

    @Test
    public void laterStagesCanReintroduceLineBreaksAfterSplitting(@TempDir Path temp) throws Exception {
        List<String> operations = new ArrayList<>();
        for (String stream : List.of("raw.lines()", "Stream.of(raw)", "Arrays.stream(raw.split(\"\\\\R\"))",
                "Arrays.stream(raw.split(\"\\\\n\"))", "Pattern.compile(\"\\\\R\").splitAsStream(raw)",
                "Pattern.compile(\"\\\\r\").splitAsStream(raw)")) {
            for (String suffix : List.of(".filter(s->!s.isBlank()).map(String::strip).findFirst().orElse(\"\")",
                    ".findAny().orElseThrow()", ".sorted().distinct().toList().get(0)",
                    ".map(String::trim).collect(Collectors.joining(\",\"))",
                    ".map(s->s+raw).collect(Collectors.joining())", ".collect(Collectors.joining(raw))",
                    ".map(s->s.replaceAll(\"\\\\R\",\" \")).collect(Collectors.joining())",
                    ".reduce(\"\",String::concat)", ".reduce(raw,(s,t)->s+t)")) {
                emit(operations, stream + suffix);
            }
            operations.add("{ Stream<String> lines=" + stream
                    + "; log.info(\"{}\",lines.collect(Collectors.joining(\" \"))); }");
        }
        emit(operations, "Stream.of(raw).flatMap(String::lines).collect(Collectors.joining())");
        emit(operations, "Stream.of(raw).flatMap(s->Stream.of(s)).collect(Collectors.joining())");
        for (String split : List.of("raw.split(\"\\\\R\",2)", "raw.split(\"\\\\n\",2)",
                "Pattern.compile(\"\\\\R\").split(raw,2)", "Pattern.compile(\"\\\\r\").split(raw,2)")) {
            operations.add("{ String[] array=" + split + "; log.info(\"{}\",array[0]); }");
            operations.add("{ String[] array=" + split + "; log.info(\"{}\",array[array.length-1]); }");
        }
        compare(temp, operations);
    }
}
