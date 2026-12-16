package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.resolution.types.ResolvedType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class LocalTypeResolutionTest {
    @Test
    public void reusesParameterAndLocalTypesAcrossNestedBlocks(@TempDir Path root) throws IOException {
        SourceFile source = parse(root, """
                import java.util.List;
                class Check<T> {
                    public Check(List<? extends T> data, String[][] matrix) {
                        List<? extends T> local = data;
                        if (matrix != null) {
                            System.out.println(data);
                            System.out.println(local);
                        }
                        System.out.println(matrix);
                        System.out.println(local);
                    }
                }
                """);

        assertReused(source, "data");
        assertReused(source, "local");
        assertReused(source, "matrix");
    }

    @Test
    public void separatesSiblingBlocksAndAFieldReferencedBeforeShadowing(@TempDir Path root) throws IOException {
        SourceFile source = parse(root, """
                class Check {
                    String value;
                    public void check() {
                        System.out.println(value);
                        {
                            Integer value = 2;
                            System.out.println(value);
                            System.out.println(value);
                        }
                        {
                            Long value = 3L;
                            System.out.println(value);
                            System.out.println(value);
                        }
                        System.out.println(value);
                    }
                }
                """);
        List<NameExpr> uses = references(source, "value");
        for (NameExpr use : uses.reversed()) {
            assertMatchesSolver(use);
        }
        assertThat(uses).extracting(use -> Types.resolve(use).orElseThrow().describe())
                .containsExactly("java.lang.String", "java.lang.Integer", "java.lang.Integer",
                        "java.lang.Long", "java.lang.Long", "java.lang.String");
    }

    @Test
    public void preservesResolutionForRepeatedCallsBeforeAndAfterShadowing(@TempDir Path root) throws IOException {
        SourceFile source = parse(root, """
                class Check {
                    String key;
                    public void check() {
                        System.out.println(key);
                        Integer key = 2;
                        System.out.print(key);
                        System.out.println(key);
                    }
                }
                """);
        List<NameExpr> uses = references(source, "key");
        assertThat(Types.resolve(uses.get(1)).orElseThrow().describe()).isEqualTo("java.lang.Integer");
        assertMatchesSolver(uses.getLast());
        assertMatchesSolver(uses.getFirst());
    }

    @Test
    public void keepsLambdaAnonymousClassAndInferredTypesSeparate(@TempDir Path root) throws IOException {
        SourceFile source = parse(root, """
                import java.util.List;
                class Check {
                    public void check(String key, String... extra) {
                        System.out.println(key);
                        Object holder = new Object() {
                            Integer key = 1;
                            Integer copy = key;
                        };
                        var values = List.of("a", "b");
                        values.forEach(item -> System.out.println(item));
                        values.forEach(item -> System.out.println(item));
                        System.out.println(extra);
                        System.out.println(extra);
                        System.out.println(key);
                    }
                }
                """);
        for (String name : List.of("key", "values", "item", "extra")) {
            for (NameExpr use : references(source, name)) {
                assertMatchesSolver(use);
            }
        }
    }

    @Test
    public void scopesTypeVariablesToTheirDeclaringMethod(@TempDir Path root) throws IOException {
        SourceFile source = parse(root, """
                class Check {
                    public <T extends Number> void number(T input) {
                        System.out.println(input);
                        System.out.println(input);
                    }
                    public void text(String input) {
                        System.out.println(input);
                        System.out.println(input);
                    }
                }
                """);
        List<NameExpr> uses = references(source, "input");
        for (NameExpr use : uses) {
            assertMatchesSolver(use);
        }
        assertThat(Types.resolve(uses.getFirst()).orElseThrow().isTypeVariable()).isTrue();
        assertThat(Types.resolve(uses.getLast()).orElseThrow().describe()).isEqualTo("java.lang.String");
    }

    public void assertReused(SourceFile source, String name) {
        List<NameExpr> uses = references(source, name);
        assertThat(uses).hasSize(2);
        ResolvedType first = Types.resolve(uses.getFirst()).orElseThrow();
        ResolvedType second = Types.resolve(uses.getLast()).orElseThrow();
        assertThat(second).isSameAs(first);
        assertMatchesSolver(uses.getLast());
    }

    public void assertMatchesSolver(NameExpr usage) {
        ResolvedType declared = usage.resolve().getType();
        String direct = declared.isConstraint() ? declared.asConstraintType().getBound().describe() : declared.describe();
        assertThat(Types.resolve(usage).orElseThrow().describe()).isEqualTo(direct);
    }

    public List<NameExpr> references(SourceFile source, String name) {
        return source.nodesOf(NameExpr.class).stream().filter(usage -> usage.getNameAsString().equals(name))
                .sorted(Comparator.comparing(usage -> usage.getBegin().orElseThrow())).toList();
    }

    public SourceFile parse(Path root, String text) throws IOException {
        Files.writeString(root.resolve("Check.java"), text);
        return new FileSystemSourceLoader().load(root).sources().getFirst();
    }
}
