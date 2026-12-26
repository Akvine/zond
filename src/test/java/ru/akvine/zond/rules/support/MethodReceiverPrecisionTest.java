package ru.akvine.zond.rules.support;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class MethodReceiverPrecisionTest {
    @Test
    public void missingReceiverIsSolvedOnceForTheEntireChain() {
        CountingSolver solver = new CountingSolver();
        CompilationUnit unit = parse(solver, """
                class Demo {
                    public void check() {
                        MissingFactory.start().a(1).b(2).c(3).d(4).e(5).f(6).g(7).finish();
                    }
                }
                """);
        List<MethodCallExpr> calls = unit.findAll(MethodCallExpr.class);
        assertThat(calls.getFirst().getNameAsString()).isEqualTo("finish");

        assertThat(Types.resolve(calls.getFirst())).isEmpty();
        int afterFirst = solver.attempts();
        assertThat(afterFirst).isPositive();
        for (MethodCallExpr call : calls) {
            if (call.getScope().orElse(null) instanceof MethodCallExpr) {
                assertThat(Types.resolve(call)).isEmpty();
                assertThat(Types.bytecodeMethod(call)).isEmpty();
            }
        }
        assertThat(solver.attempts()).isEqualTo(afterFirst);
    }

    @Test
    public void failedReturnTypeDoesNotDiscardTheDeclarationOfTheProducer() {
        CompilationUnit unit = parse(new CountingSolver(), """
                class Demo {
                    public Missing create() { return null; }
                    public void check() { create().next().read(); }
                }
                """);
        MethodCallExpr read = call(unit, "read");
        assertThat(Types.bytecodeMethod(read)).isEmpty();
        assertThat(Types.resolve(read)).isEmpty();
        assertThat(Types.declaration(call(unit, "create"))).hasValueSatisfying(method ->
                assertThat(method.getTypeAsString()).isEqualTo("Missing"));
    }

    @Test
    public void handlesGeneratedBuilderAndChainedGetterAfterTheSolverFailed(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("Demo.java"), """
                @Data @Builder @Accessors(chain = true)
                class Demo {
                    private String name;
                    public void check() {
                        Demo.builder().name("a").build().setName("b").getName().trim();
                    }
                }
                """);
        SourceFile source = new FileSystemSourceLoader().load(root).sources().getFirst();
        CompilationUnit unit = source.unit();
        Types.bytecodeMethod(call(unit, "trim"));
        assertThat(Types.resolve(call(unit, "getName")).map(ResolvedType::describe)).contains("java.lang.String");
        assertThat(Types.resolve(call(unit, "build")).map(ResolvedType::describe)).contains("Demo");
    }

    @Test
    public void independentlyResolvesOtherChainsWithTheSameNames() {
        CompilationUnit unit = parse(new CountingSolver(), """
                class Demo {
                    public int size(MissingFactory unknown, java.util.List<String> values) {
                        unknown.stream().findFirst().get().length();
                        return values.stream().findFirst().get().length();
                    }
                }
                """);
        List<MethodCallExpr> calls = unit.findAll(MethodCallExpr.class,
                expression -> expression.getNameAsString().equals("length"));
        assertThat(Types.resolve(calls.getFirst())).isEmpty();
        MethodCallExpr valid = calls.getLast();
        assertThat(Types.resolve(valid).map(ResolvedType::describe)).contains("int");
        assertThat(Types.bytecodeMethod(valid)).hasValueSatisfying(method ->
                assertThat(method.getQualifiedSignature()).isEqualTo("java.lang.String.length()"));
    }

    @Test
    public void lambdaAndOverloadedMethodsUseTheSameDeclarationAsJavaParser() {
        CompilationUnit unit = parse(new CountingSolver(), """
                class Demo {
                    public String check(java.util.List<String> values) {
                        return values.stream().map(s -> s.trim()).findFirst().orElse("").substring(1);
                    }
                }
                """);
        MethodCallExpr last = call(unit, "substring");
        assertThat(Types.resolve(last).map(ResolvedType::describe)).contains("java.lang.String");
        assertThat(Types.bytecodeMethod(last)).hasValueSatisfying(method ->
                assertThat(method.getQualifiedSignature()).isEqualTo("java.lang.String.substring(int)"));
    }

    private CompilationUnit parse(CountingSolver solver, String text) {
        ParserConfiguration configuration = new ParserConfiguration().setSymbolResolver(new JavaSymbolSolver(solver));
        return new JavaParser(configuration).parse(text).getResult().orElseThrow();
    }

    private MethodCallExpr call(CompilationUnit unit, String name) {
        return unit.findFirst(MethodCallExpr.class,
                expression -> expression.getNameAsString().equals(name)).orElseThrow();
    }

    public static final class CountingSolver extends ReflectionTypeSolver {
        private int attempts;

        @Override
        public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
            if (name.endsWith("MissingFactory")) {
                attempts++;
            }
            return super.tryToSolveType(name);
        }

        public int attempts() {
            return attempts;
        }
    }
}
