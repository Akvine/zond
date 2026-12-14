package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.NonThreadSafeCollectionInBeanRule;
import ru.akvine.zond.rules.logical.TransactionalSelfInvocationRule;
import ru.akvine.zond.rules.logical.WriteInReadOnlyTransactionRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.resources.TransactionalHttpCallRule;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Handlers;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CallResolutionPrecisionTest {
    @Test
    public void privateHelpersKeepTheMonitorOnlyWhenEveryCallerHoldsIt() {
        String bean = """
                @Component class Registry {
                    private final Map<String, Item> entries = new HashMap<>();
                    synchronized void load(Item item) { put(item); }
                    private void put(Item item) {
                        entries.put(item.key(), item);
                        item.parent().ifPresent(parent -> remember(parent));
                    }
                    private void remember(Item parent) { this.put(parent); }
                    %s
                }
                """;
        NonThreadSafeCollectionInBeanRule rule = new NonThreadSafeCollectionInBeanRule();
        assertThat(RuleTests.lines(rule, bean.formatted(""))).isEmpty();
        for (String access : List.of(
                "void write(Item item) { remember(item); }",
                "Item find(String key) { return entries.get(key); }",
                "synchronized void later(Item item) { pool.submit(() -> put(item)); }",
                "synchronized Consumer<Item> callback() { return this::remember; }",
                "synchronized void other(Registry target, Item item) { target.put(item); }")) {
            assertThat(RuleTests.lines(rule, bean.formatted(access))).as(access).containsExactly(2);
        }
    }

    @Test
    public void explicitReceiverTypeDoesNotBindToAnUnrelatedProjectClass() {
        List<SourceFile> sources = RuleTests.project(Map.of(
                "local/Gateway.java", """
                        package local;
                        public class Gateway {
                            public void send() { restTemplate.getForObject(url, String.class); }
                        }
                        """,
                "Service.java", """
                        import vendor.Gateway;
                        class Service {
                            @Transactional void call(Gateway external, local.Gateway local) {
                                external.send();
                                local.send();
                            }
                        }
                        """));
        assertThat(new TransactionalHttpCallRule().checkProject(sources)).extracting(Violation::line).containsExactly(5);
    }

    @Test
    public void diamondHierarchyIsVisitedOnceAndGenericBindingSurvivesIntermediateInterface() {
        List<SourceFile> sources = RuleTests.project(Map.of("Service.java", """
                interface Sink<T> { void push(T value); }
                interface Left<U> extends Sink<U> {}
                interface Right extends Sink<Long> {}
                class Writer implements Left<Long>, Right {
                    public void push(String text) {}
                    public void push(Long number) {}
                }
                class Service {
                    void run(Sink<Long> sink) { sink.push(1L); }
                }
                """));
        MethodCallExpr site = sources.getFirst().nodesOf(MethodCallExpr.class).getFirst();
        assertThat(CallGraph.of(sources).targetsOf(site)).extracting(m -> m.getParameter(0).getTypeAsString())
                .containsExactly("Long");
    }

    @Test
    public void resolvedMethodsSharingALineKeepTheirOwnBodies(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Service.java"), """
                class Service {
                    @Transactional void write(String key) {} void write(Long id) {}
                    void invoke() {
                        write(1L);
                        write("x");
                    }
                }
                """);
        List<SourceFile> sources = new FileSystemSourceLoader().load(dir).sources();
        CallGraph graph = CallGraph.of(sources);
        List<MethodCallExpr> calls = sources.getFirst().findAll(MethodCallExpr.class);
        assertThat(calls).allMatch(graph::isExact);
        assertThat(calls).flatExtracting(graph::targetsOf)
                .extracting(method -> method.getParameter(0).getTypeAsString())
                .containsExactly("Long", "String");
        assertThat(new TransactionalSelfInvocationRule().check(sources.getFirst()))
                .extracting(Violation::line).containsExactly(5);
    }

    @Test
    public void withoutSolverChecksAllOverloadsBeforeLookingForAnnotations() {
        String code = """
                class Service {
                    @Transactional void write(String name) {}
                    void write(long id) {}
                    @Transactional void audit(String event, Object... data) {}
                    void invoke(long id) {
                        write(id);
                        write("x");
                        write(unknown());
                        audit("start");
                        audit("finish", 1, 2);
                    }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalSelfInvocationRule(), code)).containsExactly(7, 9, 10);
    }

    @Test
    public void interfaceDispatchRespectsPackagesAndOverloadsWithoutSolver() {
        List<SourceFile> sources = RuleTests.project(Map.of(
                "orders/Port.java", "package orders; public interface Port { void send(String id); }",
                "audit/Port.java", "package audit; public interface Port { void send(String id); }",
                "audit/Writer.java", """
                        package audit;
                        class Writer implements Port {
                            public void send(String id) { restTemplate.postForObject(url, id, String.class); }
                        }
                        """,
                "orders/Writer.java", """
                        package orders;
                        class Writer implements Port {
                            public void send(String id) {}
                            public void send(Long id) { restTemplate.postForObject(url, id, String.class); }
                        }
                        """,
                "Service.java", """
                        import orders.Port;
                        class Service {
                            @Transactional void place(Port out, String id) {
                                out.send(id);
                            }
                        }
                        """));
        assertThat(new TransactionalHttpCallRule().checkProject(sources)).isEmpty();
        MethodCallExpr site = sources.stream().flatMap(file -> file.nodesOf(MethodCallExpr.class).stream())
                .filter(call -> call.getNameAsString().equals("send")).findFirst().orElseThrow();
        assertThat(CallGraph.of(sources).targetsOf(site)).singleElement()
                .satisfies(method -> assertThat(method.getBody().orElseThrow().isEmpty()).isTrue());
    }

    @Test
    public void genericInterfaceAndVarargsStillDispatchToTheRightImplementation() {
        String code = """
                interface Port<T> { void send(T id, String... labels); }
                class Writer implements Port<Long> {
                    public void send(Long id, String[] labels) { repository.save(id); }
                    public void send(String id, String[] labels) { repository.delete(id); }
                    OrderRepository repository;
                }
                class Service {
                    @Transactional(readOnly = true) void read(Port<Long> writer) {
                        writer.send(1L);
                        writer.send(2L, "a", "b");
                    }
                }
                """;
        List<SourceFile> sources = RuleTests.project(Map.of("Service.java", code));
        CallGraph graph = CallGraph.of(sources);
        for (MethodCallExpr call : sources.getFirst().nodesOf(MethodCallExpr.class)) {
            if (call.getNameAsString().equals("send")) {
                assertThat(graph.targetsOf(call)).extracting(method -> method.getParameter(0).getTypeAsString())
                        .containsExactly("Long");
            }
        }
        assertThat(new WriteInReadOnlyTransactionRule().checkProject(sources))
                .extracting(Violation::line).containsExactly(9, 10);
    }

    @Test
    public void annotationsBelongOnlyToTheOverriddenSignature() {
        String code = """
                interface Api {
                    @GetMapping("/byName") @Transactional(readOnly = true) void load(java.lang.String key);
                    void load(long id);
                }
                class Orders implements Api {
                    OrderRepository repository;
                    public void load(long id) { repository.deleteById(id); }
                    public void load(String key) { repository.deleteByName(key); }
                }
                """;
        List<SourceFile> sources = RuleTests.project(Map.of("Orders.java", code));
        ProjectClasses classes = ProjectClasses.of(sources);
        assertThat(sources.getFirst().findAll(MethodDeclaration.class))
                .filteredOn(method -> Handlers.of(method, classes).isPresent())
                .extracting(method -> method.getParameter(0).getTypeAsString()).containsExactly("String");
        assertThat(new WriteInReadOnlyTransactionRule().checkProject(sources))
                .extracting(Violation::line).containsExactly(8);
    }

    @Test
    public void shorterRouteToPreviouslyVisitedMethodFitsTheDepthLimit() {
        List<Violation> found = RuleTests.check(new TransactionalHttpCallRule(), """
                class Orders {
                    @Transactional void place() { start(); }
                    void start() { detour(); send(); }
                    void detour() { send(); }
                    void send() { finish(); }
                    void finish() { restTemplate.getForObject(url, String.class); }
                }
                """);
        assertThat(found).singleElement().satisfies(violation ->
                assertThat(violation.message()).contains("start -> send -> finish"));
    }

    @Test
    public void nestedMethodIsNotACallFromItsEnclosingMethod() {
        String code = """
                class Service {
                    @Transactional void prepare() {
                        class Deferred {
                            void later() { send(); }
                        }
                        Runnable task = new Runnable() {
                            public void run() { restTemplate.getForObject(url, String.class); }
                        };
                    }
                    void send() { restTemplate.getForObject(url, String.class); }
                }
                """;
        List<SourceFile> sources = RuleTests.project(Map.of("Service.java", code));
        MethodDeclaration prepare = sources.getFirst().nodesOf(MethodDeclaration.class).getFirst();
        assertThat(CallGraph.of(sources).callsFrom(prepare)).isEmpty();
        assertThat(new TransactionalHttpCallRule().checkProject(sources)).isEmpty();
    }

    @Test
    public void lambdaAfterFlatMapIsNotARepositoryByNameAlone(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Index.java"), """
                import java.util.Optional;
                import com.example.syntax.TypeDeclaration;
                class Index {
                    Optional<TypeDeclaration> declaration(String name) { return Optional.empty(); }
                    Optional<OrderRepository> storage(String name) { return Optional.empty(); }
                    void scan(String[] names) {
                        for (String name : names) {
                            Optional.of(name).flatMap(n -> declaration(n)).map(repository -> repository.getMethods());
                            Optional.of(name).flatMap(n -> storage(n)).map(repository -> repository.findAll());
                        }
                    }
                }
                """);
        List<SourceFile> sources = new FileSystemSourceLoader().load(dir).sources();
        assertThat(new RepositoryCallInLoopRule().checkProject(sources))
                .extracting(Violation::line).containsExactly(9);
    }
}
