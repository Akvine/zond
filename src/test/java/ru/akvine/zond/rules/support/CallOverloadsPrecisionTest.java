package ru.akvine.zond.rules.support;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.loaders.ParserSession;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class CallOverloadsPrecisionTest {
    public CompilationUnit parse(String code) {
        ParserConfiguration configuration = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setSymbolResolver(new JavaSymbolSolver(new ReflectionTypeSolver()));
        return new JavaParser(configuration).parse(code).getResult().orElseThrow();
    }

    @Test
    public void repeatedReceiverSelectionsReuseOnlyTheSameConcreteSignature() {
        ParserSession.run(() -> {
            CompilationUnit unit = parse("""
                    class Study {
                        public static class First {
                            public String label(int index) { return ""; }
                            public Long label(long index) { return 1L; }
                            public Boolean label(String text) { return true; }
                        }
                        public static class Other {
                            public Double label(int index) { return 1.0; }
                        }
                        private final First client = new First();
                        public First current() { return client; }
                        public void run(First another, int value) {
                            client.label(1);
                            another.label(value);
                            current().label(2);
                            another.label(1L);
                            another.label("key");
                        }
                        public void run(Other client) {
                            client.label(1);
                            client.label(2);
                        }
                    }
                    """);
            List<MethodCallExpr> calls = unit.findAll(MethodCallExpr.class, c -> c.getNameAsString().equals("label"));
            List<ResolvedMethodDeclaration> selected = calls.stream().map(Types::bytecodeMethod)
                    .map(value -> value.orElseThrow()).toList();
            assertThat(selected.get(0)).isSameAs(selected.get(1)).isSameAs(selected.get(2));
            assertThat(selected.get(5)).isSameAs(selected.get(6)).isNotSameAs(selected.get(0));
            assertThat(calls.stream().map(Types::resolve).map(type -> type.orElseThrow().describe()))
                    .containsExactly("java.lang.String", "java.lang.String", "java.lang.String",
                            "java.lang.Long", "java.lang.Boolean", "java.lang.Double", "java.lang.Double");
            return null;
        });
    }

    @Test
    public void genericReceiversKeepTheirOwnElementAndUnknownArgumentsAreNeverKeys() {
        ParserSession.run(() -> {
            CompilationUnit unit = parse("""
                    import java.util.*;
                    class Study {
                        public <T> void test(List<String> first, List<Integer> second, List<T> any,
                                             List<? extends Number> wide, T value) {
                            first.get(0);
                            second.get(0);
                            first.get(1);
                            any.get(0);
                            wide.get(0);
                            first.add(null);
                            any.add(value);
                            first.forEach(String::trim);
                            second.removeIf(entry -> entry > 10);
                        }
                    }
                    """);
            List<MethodCallExpr> calls = unit.findAll(MethodCallExpr.class);
            calls.forEach(Types::bytecodeMethod);
            assertThat(Types.resolve(calls.get(0)).map(ResolvedType::describe)).contains("java.lang.String");
            assertThat(Types.resolve(calls.get(1)).map(ResolvedType::describe)).contains("java.lang.Integer");
            assertThat(CallOverloads.signature(calls.get(0)))
                    .isEqualTo(CallOverloads.signature(calls.get(2))).isNotEqualTo(CallOverloads.signature(calls.get(1)));
            assertThat(calls.subList(3, calls.size())).allMatch(call -> CallOverloads.signature(call) == null);
            return null;
        });
    }

    @Test
    public void aClonedClassANewResolverAndAnonymousBodiesNeverReuseTheOriginalTable() {
        ParserSession.run(() -> {
            CompilationUnit unit = parse("""
                    class Study {
                        public void run(String name) {
                            name.trim();
                            name.trim();
                            new Runnable() {
                                public void run() { name.trim(); }
                            };
                        }
                    }
                    """);
            List<MethodCallExpr> calls = unit.findAll(MethodCallExpr.class);
            Types.bytecodeMethod(calls.getFirst()).orElseThrow();
            CallOverloads original = CallOverloads.forOwner(calls.get(1), false);
            assertThat(original).isNotNull();
            assertThat(CallOverloads.forOwner(calls.getLast(), true)).isNull();
            CompilationUnit copy = unit.clone();
            MethodCallExpr copied = copy.findFirst(MethodCallExpr.class).orElseThrow();
            assertThat(CallOverloads.forOwner(copied, false)).isNull();
            assertThat(CallOverloads.forOwner(copied, true)).isNotSameAs(original);
            assertThat(CallOverloads.forOwner(calls.get(1), false)).isSameAs(original);
            unit.setData(Node.SYMBOL_RESOLVER_KEY, new JavaSymbolSolver(new ReflectionTypeSolver()));
            assertThat(CallOverloads.forOwner(calls.get(1), false)).isNull();
            assertThat(CallOverloads.forOwner(calls.get(1), true)).isNotSameAs(original);
            return null;
        });
    }
}
