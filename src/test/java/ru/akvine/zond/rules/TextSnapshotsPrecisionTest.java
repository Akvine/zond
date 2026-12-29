package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.security.LogInjectionRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.GenericRenderingPrecisionTest.CONTACT;
import static ru.akvine.zond.rules.GenericRenderingPrecisionTest.SECRET;

public class TextSnapshotsPrecisionTest {
    private static final String HEADER = """
            import org.slf4j.Logger;
            import java.util.*;
            public class DisclosureProbe {
                public @interface RequestParam {}
                public static void run(Logger log, @RequestParam String password, @RequestParam String email) {
            """;

    public static void compare(Path temp, List<String> programs) throws Exception {
        List<String> operations = new ArrayList<>();
        for (String program : programs) {
            for (String value : List.of("password", "email")) {
                operations.add("        { " + program.replace("INPUT", value) + " }");
            }
        }
        String source = HEADER + String.join("\n", operations) + "\n    }\n}\n";
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, source, (type, logger) ->
                type.getMethod("run", org.slf4j.Logger.class, String.class, String.class)
                        .invoke(null, logger, "\nα" + SECRET, "\rβ" + CONTACT), true);
        // Обратный порядок или обрезка сохраняют часть данных. Проверяем уникальный символ, а не весь образец.
        GenericRenderingPrecisionTest.compare(source, events,
                (text, marker) -> text.contains(marker.equals(SECRET) ? "α" : "β"));
        List<Integer> multiline = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            if (MultilineLogPrecisionTest.multiline(events.get(i))) {
                multiline.add((int) HEADER.lines().count() + i + 1);
            }
        }
        assertThat(multiline).isNotEmpty().hasSizeLessThan(operations.size());
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactlyInAnyOrderElementsOf(multiline);
    }

    @Test
    public void currentAndPreviouslyCapturedTextReflectOnlyEffectiveWrites(@TempDir Path temp) throws Exception {
        List<String> operations = new ArrayList<>();
        for (String type : List.of("StringBuilder", "StringBuffer")) {
            for (String code : List.of(
                    "B x=new B(); log.info(\"{}\",x); x.append(INPUT);",
                    "B x=new B(INPUT); String text=x.toString(); x.setLength(0); log.info(\"{}\",text);",
                    "B x=new B(); String text=String.valueOf(x); x.append(INPUT); log.info(\"{}\",text);",
                    "B x=new B(); B y=x; y.append(INPUT); log.info(\"{}\",x);",
                    "B x=new B(INPUT); B y=x.append(\"a\"); y.setLength(0); log.info(\"{}\",x);",
                    "B x=new B(); B y=x.append(\"a\"); y.append(INPUT); log.info(\"{}\",x);",
                    "B x=new B(INPUT); x.delete(0,x.length()); log.info(\"{}\",x);",
                    "B x=new B(INPUT); x.replace(0,x.length(),\"a\"); log.info(\"{}\",x);",
                    "B x=new B(\"a\"); x.replace(0,1,INPUT); log.info(\"{}\",x);",
                    "B x=new B(\"a\"); x.insert(1,INPUT); x.delete(1,x.length()); log.info(\"{}\",x);",
                    "B x=new B(\"a\"); x.append(INPUT); x.delete(0,1); log.info(\"{}\",x);",
                    "B x=new B(\"a\"); x.append(INPUT); x.setLength(1); log.info(\"{}\",x);",
                    "B x=new B(\"a\"); int mark=x.length(); x.append(INPUT); x.setLength(mark); log.info(\"{}\",x);",
                    "B x=new B(\"a\"); x.append(INPUT); log.info(\"{}\",x.substring(0,1));",
                    "B x=new B(\"a\"); x.append(INPUT); log.info(\"{}\",x.subSequence(1,x.length()).toString());",
                    "B x=new B(); x.insert(0,INPUT,0,INPUT.length()); log.info(\"{}\",x);",
                    "B x=new B(); x.append(INPUT,0,0); log.info(\"{}\",x);",
                    "B x=new B(); x.append(INPUT.toCharArray(),1,0); log.info(\"{}\",x);",
                    "B x=new B(); B y=new B(); x.append(y); y.append(INPUT); log.info(\"{}\",x);",
                    "B x=new B(); B y=new B(INPUT); x.append(y); y.setLength(0); log.info(\"{}\",x);",
                    "B x=new B(INPUT); x=new B(); log.info(\"{}\",x);",
                    "B x=new B(); x=new B(INPUT); log.info(\"{}\",x);",
                    "log.info(\"{}\",new B(INPUT).delete(0,INPUT.length()).toString());",
                    "log.info(\"{}\",new B(\"ab\").append(INPUT).delete(0,INPUT.length()+2).toString());")) {
                operations.add(code.replace("B", type));
            }
        }
        compare(temp, operations);
    }

    @Test
    public void joinersKeepDelimiterAndEnvelopeOnlyWhenRendered(@TempDir Path temp) throws Exception {
        List<String> operations = new ArrayList<>();
        for (String code : List.of("x.add(INPUT);", "x.add(\"a\").add(INPUT);", "StringJoiner y=x; y.add(INPUT);",
                "x.setEmptyValue(INPUT);", "x.setEmptyValue(INPUT); x.add(\"a\");",
                "x.setEmptyValue(INPUT); x.setEmptyValue(\"a\");", "x.setEmptyValue(\"a\"); x.setEmptyValue(INPUT);",
                "StringJoiner y=new StringJoiner(\",\"); x.merge(y); y.add(INPUT);",
                "StringJoiner y=new StringJoiner(\",\"); y.add(INPUT); x.merge(y);",
                "StringJoiner y=new StringJoiner(INPUT); y.add(\"a\"); x.merge(y);",
                "StringJoiner y=new StringJoiner(INPUT); y.add(\"a\").add(\"b\"); x.merge(y);",
                "StringJoiner y=new StringJoiner(\",\",INPUT,\"\"); y.add(\"a\"); x.merge(y);",
                "StringJoiner y=new StringJoiner(\",\"); y.setEmptyValue(INPUT); x.merge(y);",
                "StringBuilder y=new StringBuilder(); x.add(y); y.append(INPUT);",
                "StringBuilder y=new StringBuilder(INPUT); x.add(y); y.setLength(0);")) {
            operations.add("StringJoiner x=new StringJoiner(\",\"); " + code + " log.info(\"{}\",x.toString());");
        }
        for (String value : List.of("new StringJoiner(INPUT).add(\"ok\").toString()",
                "new StringJoiner(INPUT).add(\"ok\").add(\"next\").toString()",
                "new StringJoiner(\",\",INPUT,\"\").setEmptyValue(\"\").toString()",
                "new StringJoiner(\",\",\"\",INPUT).setEmptyValue(\"\").add(\"a\").toString()",
                "String.join(INPUT,List.of())", "String.join(INPUT,List.of(\"a\"))",
                "String.join(INPUT,List.of(\"a\",\"b\"))", "String.join(INPUT,\"a\")",
                "String.join(INPUT,\"a\",\"b\")", "String.join(INPUT,new String[]{\"a\"})",
                "String.join(INPUT,new String[]{\"a\",\"b\"})", "String.join(\",\",List.of(INPUT))")) {
            operations.add("log.info(\"{}\"," + value + ");");
        }
        compare(temp, operations);
    }

    @Test
    public void savedLengthsReferToThePreviousContentsAndLengthsIncludeOnlyTheRightValue(@TempDir Path temp) throws Exception {
        List<String> operations = new ArrayList<>();
        for (String type : List.of("StringBuilder", "StringBuffer")) {
            for (String code : List.of(
                    "x.append(INPUT);x.setLength(mark);",
                    "x.setLength(0);x.append(INPUT);x.setLength(mark);",
                    "x.delete(0,3);x.append(INPUT);x.setLength(mark);",
                    "x.append(INPUT);x.delete(mark,x.length());",
                    "x.replace(0,3,INPUT);x.delete(mark,x.length());",
                    "x.append(INPUT);x.delete(3,INPUT.length()+3);",
                    "x.append(INPUT);x.delete(3,3+INPUT.length());",
                    "x.insert(0,INPUT);x.delete(0,INPUT.length());",
                    "x.insert(0,INPUT);x.delete(INPUT.length(),x.length());",
                    "x.insert(0,INPUT);x.replace(0,INPUT.length(),\"a\");",
                    "x.insert(0,INPUT);x.replace(INPUT.length(),x.length(),\"a\");",
                    "String saved=INPUT;x.append(saved);x.delete(mark,mark+INPUT.length());",
                    "x.append(INPUT);x.reverse().delete(0,INPUT.length());",
                    "x.append(INPUT);x.reverse().delete(INPUT.length(),x.length());",
                    "x.append(INPUT);x.delete(0,Integer.MAX_VALUE);")) {
                operations.add(type + " x=new " + type + "(\"tag\");int mark=x.length();"
                        + code + "log.info(\"{}\",x);");
            }
        }
        compare(temp, operations);
    }

    @Test
    public void takingTheLengthOfAnotherValueDoesNotProveErasure() {
        String source = """
                class Report {
                    public void report(org.slf4j.Logger log, @RequestParam String password) {
                        String stored=password;
                        StringBuilder x=new StringBuilder("tag");
                        int mark=x.length();
                        x.append(stored);
                        password="";
                        x.delete(mark,mark+password.length());
                        log.info("{}",x);
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactly(9);
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).containsExactly(9);
    }

    @Test
    public void conditionalChangesAreComparedForAllCombinationsOfTwoFlags(@TempDir Path temp) throws Exception {
        String header = HEADER.replace("String email)", "String email, boolean on, boolean other)");
        List<String> operations = new ArrayList<>();
        for (String statement : List.of(
                "if(on){x.append(INPUT);} if(on){x.setLength(0);}",
                "if(on){x.append(INPUT);} if(!on){x.setLength(0);}",
                "if(on&&other){x.append(INPUT);} if(on){x.setLength(0);}",
                "if(on||other){x.append(INPUT);} if(on){x.setLength(0);}",
                "if(on||other){x.append(INPUT);} if(!on&&!other){}else{x.setLength(0);}",
                "boolean active=on; if(active){x.append(INPUT);} if(on){x.setLength(0);}",
                "boolean active=!on; if(active){x.append(INPUT);} if(on){x.setLength(0);}",
                "x.append(on?INPUT:\"a\"); if(on){x.setLength(0);}",
                "x.append(!on?INPUT:\"a\"); if(on){x.setLength(0);}",
                "String chosen=on?INPUT:\"a\";x.append(chosen);if(on){x.setLength(0);}",
                "String chosen=!on?INPUT:\"a\";x.append(chosen);if(on){x.setLength(0);}",
                "x.append(INPUT);if(on){x.setLength(0);}else{x.delete(0,x.length());}")) {
            operations.add("{ StringBuilder x=new StringBuilder(); " + statement.replace("INPUT", "password")
                    + " log.info(\"{}\",x); }");
        }
        for (String code : List.of("if(on){x.add(\"a\");}else{x.add(\"b\");}",
                "if(on){x.add(\"a\");}if(on){x.add(\"b\");}", "if(on){x.add(\"a\");}if(!on){x.add(\"b\");}",
                "if(on){x.setEmptyValue(email);}if(on){x.add(\"a\");}",
                "if(on){x.setEmptyValue(email);}if(!on){x.add(\"a\");}",
                "x.setEmptyValue(on?email:\"ok\");if(on){x.add(\"a\");}")) {
            operations.add("{ StringJoiner x=new StringJoiner(email); " + code + " log.info(\"{}\",x); }");
        }
        String source = header + String.join("\n", operations) + "\n    }\n}\n";
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, source, (type, logger) -> {
            Method run = type.getMethod("run", org.slf4j.Logger.class, String.class, String.class,
                    boolean.class, boolean.class);
            for (int mask = 0; mask < 4; mask++) {
                run.invoke(null, logger, "\n" + SECRET, "\r" + CONTACT, (mask & 1) != 0, (mask & 2) != 0);
            }
        }, true);
        assertThat(events).hasSize(4 * operations.size());
        List<ILoggingEvent> visible = new ArrayList<>();
        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < operations.size(); i++) {
            ILoggingEvent value = events.get(i);
            for (int j = i; j < events.size(); j += operations.size()) {
                if (MultilineLogPrecisionTest.multiline(events.get(j))) {
                    value = events.get(j);
                    expected.add((int) header.lines().count() + i + 1);
                    break;
                }
            }
            visible.add(value);
        }
        GenericRenderingPrecisionTest.compare(source, visible);
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactlyInAnyOrderElementsOf(expected);
    }
}
