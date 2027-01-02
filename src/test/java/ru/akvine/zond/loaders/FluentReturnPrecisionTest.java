package ru.akvine.zond.loaders;

import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.types.ResolvedType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Types;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class FluentReturnPrecisionTest {
    private static final String CALLER = """
            package shop;
            import ext.Rows;
            public class Client {
                private final Rows<Integer> totals = Rows.numbers();
                public void verify() {
                    Rows<String> existing = Rows.text();
                    Rows<String> local = existing.matching("yes");
                    Rows<Integer> field = this.totals.matching(12);
                    String first = local.entry();
                    Rows<String> checked = Rows.text().matching("ok");
                    Rows<Integer> numbers = Rows.numbers().matching(42);
                    String text = Rows.text().entry();
                    Integer count = Rows.numbers().entry();
                    Long independent = Rows.text().valueOr(7L);
                    long found = Rows.text().matching("xyz").indexOf("y");
                    Rows.text().matching("xyz").isEmpty();
                    long selection = Rows.text().matching("xyz").length();
                    Integer typed = Rows.numbers().valueOr(8);
                    Rows<? extends Number> some = Rows.numbers();
                    Number projected = some.entry();
                    String chained = Rows.text().matching("ok").entry();
                    Rows.text().inspect(word -> {
                        if (word.isBlank()) {
                            throw new IllegalArgumentException(word.trim());
                        }
                    });
                }
            }
            """;

    public Path library(Path root) throws IOException {
        Path source = Files.createDirectories(root.resolve("src"));
        Path base = Files.writeString(source.resolve("Parent.java"), """
                package ext;
                public abstract class Parent<S extends Parent<S, E>, E> {
                    public abstract S self();
                    public long length() { return 7L; }
                    public long indexOf(String part) { return 12L; }
                    public void isEmpty() { }
                    public S matching(E expected) { return self(); }
                    public E entry() { return null; }
                    @SafeVarargs
                    public final S inspect(java.util.function.Consumer<? super E>... handlers) {
                        for (java.util.function.Consumer<? super E> handler : handlers) {
                            handler.accept(entry());
                        }
                        return self();
                    }
                    public <S> S valueOr(S fallback) { return fallback; }
                }
                """);
        Path rows = Files.writeString(source.resolve("Rows.java"), """
                package ext;
                public final class Rows<T> extends Parent<Rows<T>, T> {
                    public Rows<T> self() { return this; }
                    public static Rows<Integer> numbers() { return new Rows<>(); }
                    public static Rows<String> text() { return new Rows<>(); }
                }
                """);
        Path classes = Files.createDirectories(root.resolve("classes"));
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none",
                "-d", classes.toString(), base.toString(), rows.toString())).isZero();
        Path jar = root.resolve("model.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar));
             Stream<Path> paths = Files.walk(classes)) {
            for (Path file : paths.filter(path -> path.toString().endsWith(".class")).toList()) {
                out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, out);
                out.closeEntry();
            }
        }
        return jar;
    }

    @Test
    public void preservesAReceiverTypeAndTheSeparateElementAndMethodVariables(@TempDir Path root) throws IOException {
        Path jar = library(root);
        Path app = Files.createDirectories(root.resolve("app"));
        Path client = Files.writeString(app.resolve("Client.java"), CALLER);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none",
                "-cp", jar.toString(), "-d", root.resolve("classes").toString(), client.toString())).isZero();
        for (boolean reverse : List.of(false, true)) {
            SourceFile source = new FileSystemSourceLoader().load(app, path -> true, List.of(jar)).sources().getFirst();
            List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class);
            if (reverse) {
                calls.reversed().forEach(Types::bytecodeMethod);
            }
            assertThat(results(calls, "matching")).containsExactly(
                    "ext.Rows<java.lang.String>", "ext.Rows<java.lang.Integer>",
                    "ext.Rows<java.lang.String>", "ext.Rows<java.lang.Integer>",
                    "ext.Rows<java.lang.String>", "ext.Rows<java.lang.String>",
                    "ext.Rows<java.lang.String>", "ext.Rows<java.lang.String>");
            assertThat(results(calls, "entry")).containsExactly(
                    "java.lang.String", "java.lang.String", "java.lang.Integer", "java.lang.Number", "java.lang.String");
            assertThat(results(calls, "valueOr")).containsExactly("java.lang.Long", "java.lang.Integer");
            assertThat(results(calls, "indexOf")).containsExactly("long");
            assertThat(results(calls, "isEmpty")).containsExactly("void");
            assertThat(results(calls, "length")).containsExactly("long");
            MethodCallExpr length = calls.stream().filter(call -> call.getNameAsString().equals("length"))
                    .findFirst().orElseThrow();
            assertThat(Types.bytecodeMethod(length).orElseThrow().getQualifiedSignature()).isEqualTo("ext.Parent.length()");
            assertThat(results(calls, "inspect")).containsExactly("ext.Rows<java.lang.String>");
            assertThat(results(calls, "isBlank")).containsExactly("boolean");
            assertThat(results(calls, "trim")).containsExactly("java.lang.String");
        }
    }

    public List<String> results(List<MethodCallExpr> calls, String name) {
        return calls.stream().filter(call -> call.getNameAsString().equals(name))
                .map(call -> Types.resolve(call).map(ResolvedType::describe).orElse("?")).toList();
    }

    @Test
    public void projectionsFromBothArmsAgreeOnTheInvariantType(@TempDir Path root) throws IOException {
        String body = """
                package shop;
                import java.io.InputStream;
                import java.net.http.HttpClient;
                import java.net.http.HttpRequest;
                import java.net.http.HttpResponse;
                import java.util.List;
                import java.util.Optional;
                import java.util.concurrent.CompletableFuture;
                class Jobs {
                    private final HttpClient client;
                    public Jobs(HttpClient client) { this.client = client; }
                    public static class Handler implements HttpResponse.BodyHandler<InputStream> {
                        public HttpResponse.BodySubscriber<InputStream> apply(HttpResponse.ResponseInfo info) {
                            return HttpResponse.BodySubscribers.ofInputStream();
                        }
                    }
                    public void fetch(HttpRequest request, boolean decode) {
                        CompletableFuture<HttpResponse<InputStream>> response = client.sendAsync(request,
                                decode ? new Handler() : HttpResponse.BodyHandlers.ofInputStream());
                        CompletableFuture<HttpResponse<InputStream>> other = client.sendAsync(request,
                                decode ? HttpResponse.BodyHandlers.ofInputStream() : new Handler());
                    }
                    public interface Key<T> {}
                    public static class Id implements Key<String> {}
                    public static class Ref implements Key<String> {}
                    public static class NumberKey implements Key<Integer> {}
                    public static <T> Optional<List<T>> find(Key<T> key) { return Optional.empty(); }
                    public static <T> T choose(Key<? extends T> key, T fallback) { return fallback; }
                    public void check(boolean filter) {
                        Optional<List<String>> values = find(filter ? new Id() : new Ref());
                        Number number = choose(filter ? new NumberKey() : new NumberKey(), Double.valueOf(0.5));
                    }
                }
                """;
        Path app = Files.createDirectories(root.resolve("app"));
        Path client = Files.writeString(app.resolve("Jobs.java"), body);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none",
                "-d", root.resolve("classes").toString(), client.toString())).isZero();
        String expected = "java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<java.io.InputStream>>";
        for (boolean reverse : List.of(false, true)) {
            SourceFile source = new FileSystemSourceLoader().load(app, path -> true, List.of()).sources().getFirst();
            List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class);
            if (reverse) {
                calls = calls.reversed();
            }
            calls.forEach(Types::resolve);
            assertThat(results(calls, "sendAsync")).containsExactly(expected, expected);
            assertThat(results(calls, "find")).containsExactly("java.util.Optional<java.util.List<java.lang.String>>");
            assertThat(results(calls, "choose")).doesNotContain("java.lang.Integer");
        }
    }
}
