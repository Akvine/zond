package ru.akvine.zond.rules.quality;

import java.util.ArrayList;
import java.util.List;

/** Парные замены сохраняют сигнатуру и меняют только интересующую операцию. */
public final class MutationPrograms {
    private static final String HEADER = """
            package probes;
            import java.io.*;
            import java.net.*;
            import java.nio.file.*;
            import java.sql.*;
            import java.util.*;
            import java.util.function.*;
            import java.util.logging.Logger;
            public final class %s {
                %s
                public static %s apply(%s) throws Exception {
                    %s
                }
            }
            """;

    public record Pattern(String family, String rules, String type, String parameters, String helper,
                          String program, String safe, String defect) {
        public String source(String name, boolean mutation, boolean refactoring) {
            String body = program.replace("$OP", mutation ? defect : safe);
            String methods = helper.replace("$OP", mutation ? defect : safe);
            String source = HEADER.formatted(name, methods, type, parameters, body);
            if (refactoring) {
                source = source.replace("sampleItems", "events").replace("candidateKeys", "directory")
                        .replace("sampleValue", "row").replace("accessIndex", "selection")
                        .replace("destination", "output").replace("failure", "problem")
                        .replace("; ", ";\n        ").replace(") {", ")\n    {");
            }
            return source;
        }
    }

    public record Program(String id, int pair, Pattern pattern, boolean mutated, boolean refactored, String source) {
        public String family() {
            return pattern.family();
        }

        public String file() {
            return "probes/" + id + ".java";
        }
    }

    private MutationPrograms() {
    }

    public static List<Program> generate() {
        List<Pattern> patterns = new ArrayList<>();
        lookup(patterns);
        transport(patterns);
        jdbc(patterns);
        privacy(patterns);
        division(patterns);
        cause(patterns);
        List<Program> result = new ArrayList<>();
        for (int i = 0; i < patterns.size(); i++) {
            Pattern pattern = patterns.get(i);
            for (boolean changed : List.of(false, true)) {
                for (boolean renamed : List.of(false, true)) {
                    String id = "Program" + (result.size() + 1);
                    result.add(new Program(id, i, pattern, changed, renamed, pattern.source(id, changed, renamed)));
                }
            }
        }
        return List.copyOf(result);
    }

    public static void lookup(List<Pattern> cases) {
        String helper = "public static Predicate<Object> predicate(Collection<Object> keys) { return keys::contains; }";
        for (String use : List.of(
                "int n=0; for(Object key : sampleItems) { if (accessIndex.contains(key)) { n++; } } return n;",
                "return sampleItems.stream().filter(accessIndex::contains).count();",
                "return sampleItems.stream().filter(key -> accessIndex.contains(key)).count();",
                "return sampleItems.stream().filter(predicate(accessIndex)).count();",
                "Predicate<Object> check = predicate(accessIndex); return sampleItems.stream().filter(check).count();",
                "return sampleItems.stream().filter(forward(accessIndex)).count();")) {
            String helpers = use.contains("predicate") || use.contains("forward") ? helper : "";
            if (use.contains("forward")) {
                helpers += " public static Predicate<Object> forward(Collection<Object> other) { return predicate(other); }";
            }
            cases.add(new Pattern("lookup", "jr:71,jr:75,jr:362", "long",
                    "List<Object> sampleItems, List<Object> candidateKeys", helpers, "$OP " + use,
                    "Set<Object> accessIndex = new HashSet<>(candidateKeys);",
                    "List<Object> accessIndex = candidateKeys;"));
        }
    }

    public static void transport(List<Pattern> cases) {
        String endpoint = "URL u = URI.create(\"https://example.invalid/\" + sampleValue).toURL(); ";
        String loop = "for(String sampleValue : sampleItems) { ";
        for (String expression : List.of("link.connect();", "link.getInputStream().close();",
                "URLConnection saved = link; saved.getInputStream().close();")) {
            cases.add(new Pattern("transport", "jr:427", "void", "List<String> sampleItems", "",
                    loop + endpoint + "URLConnection link = u.openConnection(); link.setConnectTimeout(5); $OP }",
                    "", expression));
        }
        for (String expression : List.of("u.openStream().close();", "u.openConnection().getInputStream().close();",
                "load(u);")) {
            String helper = expression.equals("load(u);")
                    ? "public static void load(URL url) throws IOException { url.openStream().close(); }" : "";
            cases.add(new Pattern("transport", "jr:427", "void", "List<String> sampleItems", helper,
                    loop + "$OP " + expression + " }", "URL u = Path.of(\"programs.txt\").toUri().toURL();", endpoint));
        }
    }

    public static void jdbc(List<Pattern> cases) {
        for (String width : List.of("", "Large")) {
            String flush = "destination.execute" + width + "Batch();";
            String write = "destination.execute" + width + "Update();";
            String stage = "destination.addBatch();";
            String signature = "List<String> sampleItems, PreparedStatement destination";
            String enhanced = "for (String sampleValue : sampleItems) { destination.setString(1, sampleValue); ";
            String indexed = "for (int i=0; i<sampleItems.size(); ++i) { destination.setString(1, sampleItems.get(i)); ";
            for (String loop : List.of(enhanced, indexed)) {
                cases.add(new Pattern("jdbc", "jr:63,jr:91", "void", signature, "", loop + "$OP",
                        stage + " } " + flush, write + " }"));
            }
            cases.add(new Pattern("jdbc", "jr:63,jr:91", "void", signature, "", enhanced + stage + " $OP",
                    "} " + flush, flush + " }"));
        }
    }

    public static void privacy(List<Pattern> cases) {
        for (List<String> pair : List.of(
                List.of("password.substring(password.length())", "password.substring(0)"),
                List.of("password.repeat(0)", "password.repeat(1)"),
                List.of("password.replace(password, \"#\")", "password.replace(password, password)"),
                List.of("password.subSequence(2, 2).toString()", "password.substring(0, password.length())"),
                List.of("new String(password.toCharArray(), 0, 0)", "new String(password.toCharArray())"),
                List.of("String.copyValueOf(password.toCharArray(),0,0)", "String.copyValueOf(password.toCharArray())"))) {
            cases.add(new Pattern("privacy", "jr:155", "void", "Logger log, String password", "",
                    "String sampleValue = $OP; log.info(sampleValue);", pair.getFirst(), pair.getLast()));
        }
    }

    public static void division(List<Pattern> cases) {
        for (String prefix : List.of("int divisor = $OP;", "int value = $OP; int divisor = value;",
                "int divisor = 2 * $OP;", "int[] cells = {4}; cells[0]=$OP; int divisor=cells[0];",
                "int[] cells = {$OP}; int[] view = cells; int divisor=view[0];",
                "int divisor=source($OP);")) {
            String helper = prefix.contains("source(") ? "public static int source(int input) { return input; }" : "";
            cases.add(new Pattern("arithmetic", "jr:328", "int", "int sampleValue", helper,
                    prefix + " return sampleValue/divisor;", "1", "0"));
        }
    }

    public static void cause(List<Pattern> cases) {
        for (String wrapper : List.of("IllegalStateException", "RuntimeException", "IllegalArgumentException")) {
            for (String message : List.of("\"cannot save\"", "failure.getMessage()")) {
                cases.add(new Pattern("cause", "jr:105", "void", "IOException sampleValue", "",
                        "try { throw sampleValue; } catch (IOException failure) { throw new " + wrapper + "($OP); }",
                        message + ", failure", message));
            }
        }
    }
}
