package ru.akvine.zond.rules;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import com.sun.source.util.JavacTask;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;
import ru.akvine.zond.rules.support.ImportUses;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class ImportUsagePrecisionTest {
    private final UnusedCodeRule rule = new UnusedCodeRule();

    public static final class Source extends SimpleJavaFileObject {
        private final String code;

        public Source(String name, String code) {
            super(URI.create("string:///sample/" + name + ".java"), Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }
    }

    public Set<String> rejected(List<Source> files) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> issues = new DiagnosticCollector<>();
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(issues, Locale.ROOT, null)) {
            JavacTask task = (JavacTask) compiler.getTask(null, manager, issues,
                    List.of("-proc:none", "-Xlint:none", "--release", "21"), null, files);
            task.analyze();
        }
        return issues.getDiagnostics().stream().filter(issue -> issue.getKind() == Diagnostic.Kind.ERROR)
                .map(issue -> issue.getSource().getName()).collect(Collectors.toSet());
    }

    @Test
    public void scannerAgreesWithCompilerAfterRemovingSingleImports() throws IOException {
        List<Source> all = new ArrayList<>();
        List<Source> removed = new ArrayList<>();
        for (String body : List.of(
                "List<String> values;", "java.util.List<String> values;", "String List;",
                "public <List> List echo(List value){return value;}", "public void List(){}",
                "public List<?> make(){return List.of();}", "public void save(String List){System.out.println(List);}",
                "public void run(){class List {} List x = new List();}", "static class List {} List local;",
                "public void run(){ List<?> first = null; class List {} List x = new List(); }",
                "public Class<?> target(){return List.class;}", "String s = \"List\";",
                "public void run(){ /* List */ java.util.List.of(); }")) {
            addCase("java.util.List", body, all, removed);
        }
        for (String body : List.of("Object x = abs(-1);", "Object x = Math.abs(-1);", "int abs;",
                "public int abs(int n){return n;} int x = abs(1);",
                "java.util.function.IntUnaryOperator op = Math::abs;")) {
            addCase("static java.lang.Math.abs", body, all, removed);
        }
        addCase("static java.lang.Integer.MAX_VALUE", "int code = MAX_VALUE;", all, removed);
        addCase("static java.lang.Integer.MAX_VALUE", "int MAX_VALUE; int code=MAX_VALUE;", all, removed);
        addCase("static java.lang.Integer.MAX_VALUE",
                "int n(int code){return switch(code){case MAX_VALUE -> 1; default -> 0;};}", all, removed);
        addCase("java.util.Map", "Map.Entry<String, Integer> entry;", all, removed);
        addCase("java.util.Map", "java.util.Map.Entry<String, Integer> entry;", all, removed);
        addCase("static java.util.Map.Entry", "Entry<String, Integer> entry;", all, removed);
        addCase("java.util.Objects", "java.util.function.Predicate<String> p = Objects::isNull;", all, removed);
        addCase("java.util.Objects", "java.util.function.Predicate<String> p = java.util.Objects::isNull;", all, removed);
        addCase("java.lang.annotation.Target", "@Target({}) @interface Marker {}", all, removed);
        addCase("java.lang.annotation.Target", "@java.lang.annotation.Target({}) @interface Marker {}", all, removed);
        assertThat(rejected(all)).isEmpty();
        Set<String> needed = rejected(removed);
        assertThat(needed).isNotEmpty().hasSizeLessThan(all.size());
        for (Source source : all) {
            boolean unused = RuleTests.lines(rule, source.code).contains(2);
            assertThat(unused).as(source.code).isEqualTo(!needed.contains(source.getName()));
        }
    }

    public void addCase(String imported, String body, List<Source> all, List<Source> removed) {
        String name = "Fixture" + all.size();
        String source = "package sample;\nimport " + imported + ";\nclass " + name + " { " + body + " }";
        all.add(new Source(name, source));
        removed.add(new Source(name, source.replace("import " + imported + ";", "")));
    }

    @Test
    public void documentationLinksAndMethodParameterTypesAreDifferentFromProse() {
        String code = """
                import java.util.Map;
                import java.util.Set;
                import java.util.List;
                import java.io.IOException;
                import java.util.ArrayList;
                import java.util.HashMap;
                import java.util.Deque;
                /** A List of values. See {@link Map.Entry} and {@link #put(Set, Deque) label}.
                 * {@code ArrayList} and {@linkplain java.util.HashMap label}
                 * @throws IOException on invalid input
                 */
                class Service {}
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(3, 5, 6);
        SourceFile source = RuleTests.parse(java.nio.file.Path.of("Service.java"), code);
        assertThat(ImportUses.unused(source)).isSameAs(ImportUses.unused(source));
    }

    @Test
    public void packageAnnotationAndModuleServiceAreRealReferences() {
        String annotation = "import java.lang.Deprecated;";
        assertThat(RuleTests.lines(rule, "@Deprecated package sample;\n" + annotation)).isEmpty();
        assertThat(RuleTests.lines(rule, "import java.sql.Driver;\nmodule example { uses Driver; }")).isEmpty();
    }

    @Test
    public void enumSwitchUsesTheSelectorTypeButNotTheStaticImport() {
        String code = """
                import static java.time.DayOfWeek.MONDAY;
                class Check {
                    public boolean work(java.time.DayOfWeek day) {
                        return switch (day) { case MONDAY -> false; default -> true; };
                    }
                }
                """;
        JavaParser parser = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setSymbolResolver(new JavaSymbolSolver(new ReflectionTypeSolver())));
        SourceFile source = new SourceFile(java.nio.file.Path.of("Check.java"),
                parser.parse(code).getResult().orElseThrow());
        assertThat(ImportUses.unused(source)).containsExactly(source.unit().getImport(0));
    }

    @Test
    public void onlyUsedStaticImportsKeepTheDeclaringTypeAlive() {
        String support = """
                package sample;
                public class Support {
                    public static void trigger() {}
                    public static int STATUS;
                    public static class Nested { public static void trigger() {} }
                }
                """;
        String main = """
                package sample;
                import static sample.Support.%s;
                public class Main {
                    public static void main(String[] args) { %s }
                }
                """;
        for (String[] pair : List.of(
                new String[]{"trigger", "trigger();", "int trigger = 2;"},
                new String[]{"trigger", "trigger();", "/* trigger(); */"},
                new String[]{"STATUS", "int code = STATUS;", "int STATUS = 1; int code = STATUS;"},
                new String[]{"Nested", "Nested.trigger();", ""})) {
            UnusedClassRule unused = new UnusedClassRule();
            List<Integer> expected = pair[0].equals("Nested") ? List.of() : List.of(5);
            assertThat(RuleTests.checkProject(unused, Map.of("Support.java", support,
                    "Main.java", main.formatted(pair[0], pair[1])))).as(pair[1])
                    .extracting(issue -> issue.line()).containsExactlyElementsOf(expected);
            assertThat(RuleTests.checkProject(unused, Map.of("Support.java", support,
                    "Main.java", main.formatted(pair[0], pair[2])))).as(pair[2]).singleElement()
                    .satisfies(issue -> assertThat(issue.message()).contains("'Support'"));
        }
    }

    @Test
    public void memberIsVisibleInBodyButNotInAnnotationOrExtendsClause() {
        for (String declaration : List.of("class Role", "interface Role", "enum Role", "record Role(int id)")) {
            String prefix = declaration.startsWith("enum") ? "ACTIVE;" : "";
            String template = """
                    package sample;
                    import static sample.Role.CODE;
                    %s %s {
                        %s
                        public static final String CODE = "print";
                        %s public static final String FLAG = "other";
                    }
                    """;
            String annotation = "@SuppressWarnings(CODE)";
            assertThat(RuleTests.lines(rule, template.formatted(annotation, declaration, prefix, ""))).isEmpty();
            assertThat(RuleTests.lines(rule, template.formatted("", declaration, prefix, annotation)))
                    .containsExactly(2);
        }
        String header = """
                package sample;
                import sample.Records.Entry;
                class Records extends java.util.ArrayList<Entry> {
                    public static class Entry {}
                    Entry value;
                }
                """;
        assertThat(RuleTests.lines(rule, header)).isEmpty();
        assertThat(RuleTests.lines(rule, header.replace("ArrayList<Entry>", "ArrayList<String>"))).containsExactly(2);
    }

    @Test
    public void importCannotBeRescuedByAMatchingFieldOrByCommentedOutCode() {
        String model = """
                import static java.lang.Integer.SIZE;
                import java.util.Date;
                class Page {
                    private final int SIZE = 1;
                    public int size() { return SIZE; }
                    // private Date scheduledAt;
                }
                """;
        assertThat(RuleTests.lines(rule, model)).containsExactly(1, 2);
    }
}
