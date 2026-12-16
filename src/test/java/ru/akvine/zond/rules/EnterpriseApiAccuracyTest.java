package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.DeprecatedLibraryCallRule;
import ru.akvine.zond.rules.codesmell.LoggerWrongClassRule;
import ru.akvine.zond.rules.codesmell.StaticMethodThroughInstanceRule;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;
import ru.akvine.zond.rules.logical.IgnoredFailedFutureRule;
import ru.akvine.zond.rules.logical.IncompatibleTypesRule;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

public class EnterpriseApiAccuracyTest {
    @Test
    public void explainsBothProblemsAtOneLookup() {
        List<Violation> issues = RuleTests.check(new IncompatibleTypesRule(), """
                import java.util.Map;
                class Settings {
                    public void configure(Map<String, String> target, Map<String, String> changes) {
                        target.get(changes);
                        target.putAll(changes);
                    }
                }
                """);
        assertThat(issues).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("Результат get не используется"));
    }

    @Test
    public void preservesDiagnosticsWhenDeserializationFails() {
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), """
                class Snapshot {
                    public Object read() {
                        try { return stream.readObject(); }
                        catch (ClassNotFoundException failure) {
                            String text = failure.getMessage();
                            throw new IllegalStateException(text);
                        }
                    }
                }
                """)).containsExactly(6);
    }

    @Test
    public void acceptsExpectedLookupFailureAndPreservedCauses() {
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), """
                class Lookup {
                    public Object read(String name) {
                        try { Class.forName(name); }
                        catch (ClassNotFoundException e) { throw new IllegalArgumentException(name); }
                        try { return stream.readObject(); }
                        catch (ClassNotFoundException e) {
                            if (strict) { throw new RuntimeException(e.getMessage(), e); }
                            RuntimeException error = new RuntimeException(name);
                            error.initCause(e);
                            throw error;
                        }
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void checksTheActualLoggerCategory() {
        assertThat(RuleTests.lines(new LoggerWrongClassRule(), """
                import org.apache.commons.logging.LogFactory;
                import static org.apache.commons.logging.LogFactory.getLog;
                class Invoice {
                    Object a = LogFactory.getLog(User.class);
                    Object b = getLog(User.class.getName());
                    Object c = org.apache.commons.logging.LogFactory.getLog(User.class);
                    Object d = LoggerFactory.getLogger(lookup(User.class));
                    class Detail { Object e = LogFactory.getLog(Invoice.class); }
                }
                """)).containsExactly(4, 5, 6);
        assertThat(RuleTests.lines(new LoggerWrongClassRule(), """
                import app.LogFactory;
                class Invoice { Object a = LogFactory.getLog(User.class); }
                """)).isEmpty();
    }

    @Test
    public void acceptsCommonLoggerCategoryAndLazyFactory() {
        assertThat(RuleTests.lines(new LoggerWrongClassRule(), """
                import org.apache.commons.logging.LogFactory;
                class Store extends Base implements Service {
                    Object log = LogFactory.getLog(Service.class);
                    Object debug = LoggerFactory.getLogger(Base.class);
                    public Object category() { return LogFactory.getLog(Other.class); }
                }
                """)).isEmpty();
    }

    @Test
    public void acceptsImplicitResultsOfSwitchExpressions() {
        assertThat(RuleTests.lines(new IgnoredFailedFutureRule(), """
                import reactor.core.publisher.Mono;
                class Handler {
                    public Object result(int code, Exception e) {
                        return switch (code) {
                            case 0 -> Mono.error(e);
                            default -> { Mono.error(e); yield Mono.empty(); }
                        };
                    }
                }
                """)).containsExactly(6);
    }

    @Test
    public void distinguishesPerConnectionSettingsFromTheSharedDefault() {
        assertThat(RuleTests.lines(new StaticMethodThroughInstanceRule(), """
                import java.net.HttpURLConnection;
                class Client {
                    public void configure(HttpURLConnection request) {
                        request.setFollowRedirects(false);
                        request.setInstanceFollowRedirects(false);
                        HttpURLConnection.setFollowRedirects(false);
                    }
                }
                """)).containsExactly(4);
        assertThat(RuleTests.lines(new StaticMethodThroughInstanceRule(), """
                import app.HttpURLConnection;
                class Client {
                    public void configure(HttpURLConnection request) { request.setFollowRedirects(false); }
                }
                """)).isEmpty();
    }

    @Test
    public void detectsDroppedErrorsButAcceptsReturnedAndForwardedErrors() {
        assertThat(RuleTests.lines(new IgnoredFailedFutureRule(), """
                import java.util.concurrent.*;
                import reactor.core.publisher.Mono;
                class Service {
                    public Object load(Exception e) {
                        CompletableFuture.failedStage(e);
                        Mono.error(e);
                        java.util.concurrent.CompletableFuture.failedFuture(e);
                        log(CompletableFuture.failedFuture(e));
                        return Mono.error(e);
                    }
                    public Object handle(Exception e) {
                        return CompletableFuture.supplyAsync(() -> CompletableFuture.failedFuture(e));
                    }
                }
                """)).containsExactly(5, 6, 7);
        assertThat(RuleTests.lines(new IgnoredFailedFutureRule(), """
                import app.Mono;
                class Service { public void report(Exception e) { Mono.error(e); } }
                """)).isEmpty();
    }

    @Test
    public void resolvesExactOverloadAgainstInstalledLibrary(@TempDir Path temp) throws IOException {
        Path library = Files.writeString(temp.resolve("Reader.java"), """
                package api;
                public class Reader {
                    @Deprecated public Object reader(Class<?> type) { return null; }
                    public Object reader(String name) { return null; }
                    public static void reset() {}
                }
                """);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", temp.toString(), library.toString())).isZero();
        // Javassist на Windows может удерживать дескриптор открытым до завершения JVM.
        Path jar = Files.createTempFile(Files.createDirectories(Path.of("build/tmp/contracts")), "reader", ".jar");
        jar.toFile().deleteOnExit();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("api/Reader.class"));
            Files.copy(temp.resolve("api/Reader.class"), out);
            out.closeEntry();
        }
        Path src = Files.createDirectory(temp.resolve("src"));
        Files.writeString(src.resolve("Client.java"), """
                import api.Reader;
                class Client {
                    public void run(Reader instance) {
                        new Reader().reader(Client.class);
                        instance.reader("name");
                        instance.reset();
                        Reader.reset();
                    }
                    @Deprecated public void legacy(Reader instance) { instance.reader(String.class); }
                }
                """);
        SourceFile client = new FileSystemSourceLoader().load(src, path -> true, List.of(jar), 1).sources().getFirst();
        assertThat(new DeprecatedLibraryCallRule().check(client)).extracting(Violation::line).containsExactly(4);
        assertThat(new StaticMethodThroughInstanceRule().check(client)).extracting(Violation::line).containsExactly(6);
        SourceFile unresolved = new FileSystemSourceLoader().load(src, path -> true, List.of(), 1).sources().getFirst();
        assertThat(new DeprecatedLibraryCallRule().check(unresolved)).isEmpty();
    }
}
