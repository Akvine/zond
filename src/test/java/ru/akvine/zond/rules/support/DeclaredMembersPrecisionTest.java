package ru.akvine.zond.rules.support;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

public class DeclaredMembersPrecisionTest {
    @Test
    public void visitsMembersOnceForRepeatedHitsAndMisses() {
        CountingType type = new CountingType();
        type.setName("Large");
        for (int index = 0; index < 256; index++) {
            type.addField("int", "value" + index);
            type.addMethod("read" + index);
        }
        MethodDeclaration caller = type.addMethod("use");
        type.memberReads = 0;

        for (int index = 0; index < 256; index++) {
            assertThat(LocalTypes.findField(caller, "value" + index)).isPresent();
            assertThat(LocalTypes.findField(caller, "missing" + index)).isEmpty();
            assertThat(MethodCalls.findCallee(new MethodCallExpr("read" + index), type)).isPresent();
            assertThat(MethodCalls.findCallee(new MethodCallExpr("absent" + index), type)).isEmpty();
        }
        assertThat(type.memberReads).isOne();
    }

    @Test
    public void preservesDeclarationOrderAndSeparatesFieldsFromMethods() {
        ClassOrInterfaceDeclaration type = parse("""
                class Sample {
                    int count, total;
                    String count;
                    void count(String value) {}
                    void count(int value) {}
                    void count(String... values) {}
                    class Nested { void count() {} int nested; }
                }
                """);
        DeclaredMembers index = DeclaredMembers.of(type);
        assertThat(index.field("count").orElseThrow()).isSameAs(type.getFields().getFirst().getVariable(0));
        assertThat(index.field("total").orElseThrow()).isSameAs(type.getFields().getFirst().getVariable(1));
        assertThat(index.field("nested")).isEmpty();
        List<MethodDeclaration> overloads = index.methods("count");
        assertThat(overloads).containsExactlyElementsOf(type.getMethodsByName("count"));
        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(overloads::clear);
        assertThat(MethodCalls.findCallee(new MethodCallExpr("count"), type).orElseThrow())
                .isSameAs(overloads.getLast());
    }

    @Test
    public void keepsEnclosingFieldsAndAnonymousConstructorArgumentsInTheirScopes() {
        ClassOrInterfaceDeclaration type = parse("""
                class Sample {
                    long id;
                    class Nested {
                        String id;
                        void check() { consume(this.id, Sample.this.id, id); }
                    }
                    Object item = new Holder(id) {
                        Integer id;
                        Integer copy = id;
                    };
                }
                """);
        MethodCallExpr call = type.findFirst(MethodCallExpr.class).orElseThrow();
        ClassOrInterfaceDeclaration nested = call.findAncestor(ClassOrInterfaceDeclaration.class).orElseThrow();
        VariableDeclarator outerField = type.getFields().getFirst().getVariable(0);
        VariableDeclarator innerField = nested.getFields().getFirst().getVariable(0);
        assertThat(LocalTypes.findDeclaration(call.getArgument(0)).orElseThrow()).isSameAs(innerField);
        assertThat(LocalTypes.findDeclaration(call.getArgument(1)).orElseThrow()).isSameAs(outerField);
        assertThat(LocalTypes.findDeclaration(call.getArgument(2)).orElseThrow()).isSameAs(innerField);

        ObjectCreationExpr anonymous = type.findFirst(ObjectCreationExpr.class).orElseThrow();
        List<VariableDeclarator> body = anonymous.findAll(VariableDeclarator.class);
        assertThat(LocalTypes.findDeclaration(anonymous.getArgument(0)).orElseThrow()).isSameAs(outerField);
        assertThat(LocalTypes.findDeclaration(body.getLast().getInitializer().orElseThrow()).orElseThrow())
                .isSameAs(body.getFirst());
    }

    @Test
    public void resolvesUnannotatedOverloadsBeforeRestrictingToProxyMethods() {
        ClassOrInterfaceDeclaration type = parse("""
                import org.springframework.transaction.annotation.Transactional;
                class Sample {
                    @Transactional public void save(String value) {}
                    public void save(int value) {}
                    @Transactional public void flush() {}
                    public void run() { save(1); save("yes"); save(unknown); this.flush(); }
                }
                """);
        List<ProxyAnnotations.SelfInvocation> calls = ProxyAnnotations.selfInvocations(type, Set.of("Transactional"));
        assertThat(calls).extracting(invocation -> invocation.call().toString())
                .containsExactly("save(\"yes\")", "this.flush()");
        assertThat(calls.getFirst().callee()).isSameAs(type.getMethodsByName("save").getFirst());
    }

    @Test
    public void neverReturnsNodesFromAnotherCopyOfTheSameSource() {
        ClassOrInterfaceDeclaration original = parse("class Sample { int n; void run() {} }");
        DeclaredMembers index = DeclaredMembers.of(original);
        ClassOrInterfaceDeclaration copy = original.clone();
        DeclaredMembers copied = DeclaredMembers.of(copy);
        assertThat(copied.field("n").orElseThrow()).isSameAs(copy.getFields().getFirst().getVariable(0));
        assertThat(copied.methods("run").getFirst()).isSameAs(copy.getMethods().getFirst());
        assertThat(DeclaredMembers.of(original)).isSameAs(index);
    }

    @Test
    public void sharesOneCompleteIndexAcrossConcurrentRules() throws Exception {
        ClassOrInterfaceDeclaration type = parse("class Sample { int n; void run() {} void run(int n) {} }");
        CountDownLatch start = new CountDownLatch(1);
        List<Future<DeclaredMembers>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            for (int index = 0; index < 16; index++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return DeclaredMembers.of(type);
                }));
            }
            start.countDown();
            for (Future<DeclaredMembers> result : results) {
                DeclaredMembers members = result.get(10, TimeUnit.SECONDS);
                assertThat(members).isSameAs(DeclaredMembers.of(type));
                assertThat(members.field("n")).isPresent();
                assertThat(members.methods("run")).hasSize(2);
            }
        }
    }

    public static ClassOrInterfaceDeclaration parse(String code) {
        return StaticJavaParser.parse(code).getClassByName("Sample").orElseThrow();
    }

    /** Считаем обращения к списку членов независимо от скорости машины. */
    public static final class CountingType extends ClassOrInterfaceDeclaration {
        private int memberReads;

        @Override
        public NodeList<BodyDeclaration<?>> getMembers() {
            memberReads++;
            return super.getMembers();
        }
    }
}
