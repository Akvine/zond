package ru.akvine.zond.rules;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.ConditionalMaskRule;
import ru.akvine.zond.rules.codesmell.ProtectedMutableStateRule;
import ru.akvine.zond.rules.codesmell.RedundantConstructorTypeArgumentsRule;
import ru.akvine.zond.rules.codesmell.RedundantDelegateThrowsRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class DelegateContractsAccuracyTest {
    private static final String REGISTRY = """
            import java.util.Map;
            import java.util.HashMap;
            abstract class Registry<K, V> {
                protected final Map<K, V> index = new HashMap<>();
                public void put(K key, V value) { index.put(key, value); }
                public V get(K key) { return index.get(key); }
            }
            """;

    @Test
    public void limitsFieldAdviceToObservableAccesses() {
        ProtectedMutableStateRule rule = new ProtectedMutableStateRule();
        assertThat(RuleTests.lines(rule, REGISTRY)).containsExactly(4);
        assertThat(RuleTests.lines(rule, REGISTRY.replace("protected", "private"))).isEmpty();
        assertThat(RuleTests.lines(rule, REGISTRY.replace("protected", "@Deprecated protected"))).isEmpty();
        assertThat(RuleTests.lines(rule, REGISTRY.replace("index.get(key)", "null"))).isEmpty();
        assertThat(RuleTests.lines(rule, REGISTRY.replace("index.put(key, value);", ""))).isEmpty();
    }

    @Test
    public void doesNotHideStateAccessedBySubclassesOrByName() {
        ProtectedMutableStateRule rule = new ProtectedMutableStateRule();
        for (String access : List.of("index.clear()", "super.index.clear()", "this.index.clear()",
                "System.out.println(\"index\")")) {
            assertThat(RuleTests.checkProject(rule, Map.of("Registry.java", REGISTRY, "Child.java",
                    "class Child extends Registry { public void reset() { " + access + "; } }"))).isEmpty();
        }
    }

    @Test
    public void avoidsFieldAdviceIfReferenceEscapes() {
        assertThat(RuleTests.lines(new ProtectedMutableStateRule(), REGISTRY.replace("public V get",
                "public Map<K, V> export() { return index; } public V get"))).isEmpty();
    }

    @Test
    public void identifiesUnparenthesizedMaskOnEitherBranch() {
        assertThat(RuleTests.lines(new ConditionalMaskRule(), """
                class Packet {
                    public int read(boolean first, int raw) {
                        int a = first ? raw : Integer.MAX_VALUE & raw;
                        int b = first ? raw & 255 : (raw | 8);
                        return first ? (raw & 255) : (raw & Integer.MAX_VALUE);
                    }
                }
                """)).containsExactly(3, 4);
    }

    @Test
    public void ignoresBooleanBranchesAndExplicitMaskOfWholeResult() {
        assertThat(RuleTests.lines(new ConditionalMaskRule(), """
                class Packet {
                    public static final boolean VALID_MASK = true;
                    public boolean flag(boolean a, boolean b) { return a ? b & VALID_MASK : b; }
                    public boolean valid(boolean a, boolean b) { return a ? a & b : a || b; }
                    public int read(boolean first, int raw) { return (first ? raw : 0) & 255; }
                }
                """)).isEmpty();
    }

    @Test
    public void infersDiamondFromDelegatedConstructor() {
        String code = """
                import java.util.*;
                class Menu {
                    public Menu(String name) { this(name, new ArrayList<Menu>()); }
                    public Menu(String name, List<Menu> entries) {}
                }
                """;
        RedundantConstructorTypeArgumentsRule rule = new RedundantConstructorTypeArgumentsRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(3);
        assertThat(RuleTests.lines(rule, code.replace("<Menu>()", "<>()"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("List<Menu> entries", "List<?> entries"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("List<Menu> entries", "Object entries"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("List<Menu> entries", "List<Menu>... entries"))).isEmpty();
    }

    @Test
    public void rejectsOverloadChangesAndConflictingTypeVariables() {
        String code = """
                import java.util.*;
                class Batch<T> {
                    public Batch() { this(new ArrayList<T>()); }
                    public Batch(List<T> items) {}
                    public Batch(Collection<String> items) {}
                }
                """;
        RedundantConstructorTypeArgumentsRule rule = new RedundantConstructorTypeArgumentsRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("public Batch(Collection<String> items) {}", "")
                .replace("public Batch()", "public <T> Batch()"))).isEmpty();
    }

    @Test
    public void reportsOnlyExceptionsMissingFromTheResolvedOverload() {
        String code = """
                import java.io.IOException;
                import java.sql.SQLException;
                class Store {
                    public static String fetch(int id) throws IOException { return ""; }
                    public static String fetch(String name) throws SQLException { return name; }
                    public static String read(String name) throws IOException, SQLException { return fetch(name); }
                }
                """;
        assertThat(delegates(code)).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(6);
            assertThat(finding.message()).contains("IOException");
        });
        assertThat(delegates(code.replace("IOException, SQLException", "SQLException"))).isEmpty();
    }

    @Test
    public void respectsCheckedExceptionsFromNestedCallsAndConstructors() {
        assertThat(delegates("""
                import java.io.*;
                class Store {
                    public static String read(Object input) { return input.toString(); }
                    public static String open(String path) throws IOException { return read(new FileInputStream(path)); }
                    public static int next(InputStream in) throws IOException { return in.read(); }
                    public static String inspect(InputStream in) throws IOException { return read(next(in)); }
                }
                """)).isEmpty();
    }

    @Test
    public void permitsSafeObjectCreationAndDistinguishesUnresolvedTargets() {
        assertThat(delegates("""
                import java.io.IOException;
                class Store {
                    public static String read(Object input) { return input.toString(); }
                    public static String open() throws IOException { return read(new StringBuilder()); }
                    public static String unknown() throws IOException { return read(new Missing()); }
                    public static String remote() throws IOException { return remote.readFile(); }
                }
                """)).extracting(Violation::line).containsExactly(4);
    }

    @Test
    public void excludesDynamicContractsAndAmbiguousFallbacks() {
        assertThat(RuleTests.lines(new RedundantDelegateThrowsRule(), """
                import java.io.IOException;
                class Store {
                    public static String fetch(int id) { return ""; }
                    public static String fetch(String name) throws IOException { return name; }
                    public static String parse(int id) throws IOException { return fetch(id); }
                    public String api(int id) throws IOException { return fetch(id); }
                    public static String missing(int id) throws IOException { return unavailable(id); }
                }
                """)).isEmpty();
    }

    @Test
    public void supportsUniqueLocalCallWithoutClasspath() {
        assertThat(RuleTests.lines(new RedundantDelegateThrowsRule(), """
                import java.io.IOException;
                class Facade {
                    private static String value(String id) { return id; }
                    public static String get(String id) throws IOException { return value(id); }
                }
                """)).containsExactly(4);
    }

    public List<Violation> delegates(String code) {
        JavaParser parser = new JavaParser(new ParserConfiguration()
                .setSymbolResolver(new JavaSymbolSolver(new ReflectionTypeSolver())));
        CompilationUnit unit = parser.parse(code).getResult().orElseThrow();
        return new RedundantDelegateThrowsRule().check(new SourceFile(Path.of("Store.java"), unit));
    }
}
