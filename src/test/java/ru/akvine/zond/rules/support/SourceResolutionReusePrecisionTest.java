package ru.akvine.zond.rules.support;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.resolution.types.ResolvedPrimitiveType;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.loaders.ParserSession;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class SourceResolutionReusePrecisionTest {
    public CompilationUnit parse(String source) {
        ParserConfiguration configuration = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setSymbolResolver(new JavaSymbolSolver(new ReflectionTypeSolver()));
        return new JavaParser(configuration).parse(source).getResult().orElseThrow();
    }

    public List<NameExpr> uses(CompilationUnit unit) {
        return unit.findAll(NameExpr.class, name -> name.getNameAsString().equals("value"));
    }

    public String type(NameExpr usage) {
        return Types.resolve(usage).map(ResolvedType::describe).orElse("?");
    }

    @Test
    public void repeatedFieldsRespectLocalShadowsParametersMembersAndAnonymousTypes() {
        ParserSession.run(() -> {
            List<NameExpr> names = uses(parse("""
                    class Sample {
                        private String value;
                        public String initial() { return value; }
                        public String second() { return value; }
                        public int asInt(int value) { return value; }
                        public long asLong() { long value = 2L; return value; }
                        public class Nested {
                            private boolean value;
                            public boolean nested() { return value; }
                        }
                        public Runnable create() {
                            return new Runnable() {
                                private double value;
                                public void run() { consume(value); }
                            };
                        }
                        public String last() { return value; }
                    }
                    """));
            assertThat(type(names.getFirst())).isEqualTo("java.lang.String");
            assertThat(FieldBindings.lookup(names.get(1))).isNotNull();
            assertThat(FieldBindings.lookup(names.get(2))).isNull();
            assertThat(FieldBindings.lookup(names.get(3))).isNull();
            assertThat(FieldBindings.lookup(names.get(4))).isNull();
            assertThat(FieldBindings.lookup(names.get(5))).isNull();
            assertThat(names.stream().map(this::type)).containsExactly("java.lang.String", "java.lang.String",
                    "int", "long", "boolean", "double", "java.lang.String");
            return null;
        });
    }

    @Test
    public void clonedTreeDoesNotReuseAnotherTreesFieldsOrReplaceThemInTheOriginal() {
        ParserSession.run(() -> {
            CompilationUnit unit = parse("""
                    class Sample {
                        private String value;
                        public String first(){ return value; }
                        public String second(){ return value; }
                    }
                    """);
            List<NameExpr> original = uses(unit);
            assertThat(type(original.getFirst())).isEqualTo("java.lang.String");
            CompilationUnit copy = unit.clone();
            NameExpr read = uses(copy).getLast();
            assertThat(FieldBindings.lookup(read)).isNull();
            VariableDeclarator other = copy.findFirst(VariableDeclarator.class).orElseThrow();
            FieldBindings.remember(read, other, ResolvedPrimitiveType.INT);
            assertThat(FieldBindings.lookup(read).describe()).isEqualTo("int");
            assertThat(FieldBindings.lookup(original.getLast()).describe()).isEqualTo("java.lang.String");
            return null;
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain()", "number()", "over(42)", "over(\"abc\")", "echo(\"abc\")",
            "identity(42)", "java.util.List.of(\"abc\").get(0)", "items.get(0)", "values().get(0)",
            "items.stream().map(x -> x.trim()).findFirst().orElse(\"\")", "items.toArray(new String[0])"})
    public void selectingADeclarationBeforeCalculatingTheResultPreservesJavaParserSubstitution(String expression) {
        String source = """
                import java.util.*;
                class Sample {
                    private List<String> items;
                    public int number() { return 7; }
                    public String plain() { return "plain"; }
                    public Long over(int value) { return 1L; }
                    public Boolean over(String value) { return true; }
                    public <T> T echo(T value) { return value; }
                    public <T> T identity(T value) { return value; }
                    public List<String> values() { return items; }
                    public Object evaluate() { return %s; }
                }
                """.formatted(expression);
        ParserSession.run(() -> {
            List<String> expected = new ArrayList<>();
            for (MethodCallExpr expressionNode : parse(source).findAll(MethodCallExpr.class)) {
                expected.add(expressionNode.calculateResolvedType().describe());
            }
            List<String> resolved = new ArrayList<>();
            for (MethodCallExpr expressionNode : parse(source).findAll(MethodCallExpr.class)) {
                Types.bytecodeMethod(expressionNode);
                resolved.add(Types.resolve(expressionNode).map(ResolvedType::describe).orElse("?"));
            }
            assertThat(resolved).containsExactlyElementsOf(expected);
            return null;
        });
    }

    @Test
    public void resolvingAnUnknownIntermediateFirstDoesNotTryTheSameFailedReceiverAgain() {
        ParserSession.run(() -> {
            MethodReceiverPrecisionTest.CountingSolver solver = new MethodReceiverPrecisionTest.CountingSolver();
            ParserConfiguration configuration = new ParserConfiguration().setSymbolResolver(new JavaSymbolSolver(solver));
            CompilationUnit unit = new JavaParser(configuration).parse("""
                    class Demo {
                        public void use() { MissingFactory.create().next().read(); }
                    }
                    """).getResult().orElseThrow();
            MethodCallExpr first = unit.findFirst(MethodCallExpr.class, call -> call.getNameAsString().equals("create"))
                    .orElseThrow();
            assertThat(Types.resolve(first)).isEmpty();
            int attempts = solver.attempts();
            assertThat(attempts).isPositive();
            for (MethodCallExpr call : unit.findAll(MethodCallExpr.class)) {
                if (call != first) {
                    assertThat(Types.resolve(call)).isEmpty();
                    assertThat(Types.bytecodeMethod(call)).isEmpty();
                }
            }
            assertThat(solver.attempts()).isEqualTo(attempts);
            return null;
        });
    }

    @Test
    public void hierarchySupportsExactNamesAndImplicitEnumBase() {
        CompilationUnit unit = parse("""
                class Probe {
                    public void consume(java.time.DayOfWeek value) { System.out.println(value); }
                    public void consume(java.util.ArrayList<String> value) { System.out.println(value); }
                    public void consume(java.util.stream.Stream<Integer> value) { System.out.println(value); }
                }
                """);
        List<NameExpr> names = uses(unit);
        assertThat(Types.isKindOf(names.get(0), java.util.Set.of("java.lang.Enum"))).contains(true);
        assertThat(Types.isKindOf(names.get(0), java.util.Set.of("Enum"))).contains(true);
        assertThat(Types.isKindOf(names.get(1), java.util.Set.of("java.util.List"))).contains(true);
        assertThat(Types.isKindOf(names.get(1), java.util.Set.of("java.awt.List"))).contains(false);
        assertThat(Types.isKindOf(names.get(2), java.util.Set.of("java.util.stream.Stream"))).contains(true);
        assertThat(Types.isKindOf(names.get(2), java.util.Set.of("local.Stream"))).contains(false);
    }
}
