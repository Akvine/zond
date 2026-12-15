package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;
import ru.akvine.zond.rules.logical.CheckReturnValueRule;
import ru.akvine.zond.rules.logical.IgnoredResultRule;
import ru.akvine.zond.rules.logical.PureCallResultIgnoredRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ReturnContractAccuracyTest {
    @Test
    public void reportsOnlyExplicitInvalidContractsOncePerDeclaration() {
        String code = """
                @CheckReturnValue class Jobs {
                    @com.google.errorprone.annotations.CheckReturnValue void clear() {}
                    @CheckReturnValue java.lang.Void end() { return null; }
                    @CanIgnoreReturnValue void update() {}
                    @CanIgnoreReturnValue @CheckReturnValue void conflict() {}
                    void flush() {}
                    java.lang.Void finish() { return null; }
                    @CanIgnoreReturnValue int touch() { return 1; }
                    @CanIgnoreReturnValue @CheckReturnValue Jobs() {}
                }
                @CheckReturnValue @CanIgnoreReturnValue class Conflict {}
                class Void {}
                class Result {
                    @CheckReturnValue Void run() { return new Void(); }
                    @CheckReturnValue java.lang.Void empty() { return null; }
                }
                """;
        assertThat(RuleTests.checkProject(new CheckReturnValueRule(), Map.of("Jobs.java", code)))
                .extracting(Violation::line).containsExactlyInAnyOrder(2, 3, 4, 5, 9, 11, 15);
    }

    @Test
    public void followsExplicitImplicitAndAnonymousConstructorsAcrossFiles() {
        String types = """
                class Receipt {
                    @CheckReturnValue Receipt() {}
                    Receipt(int amount) {}
                    class Detail { @CheckReturnValue Detail() {} }
                    @CheckReturnValue static class Header {}
                }
                @CheckReturnValue class Token {
                    Token() {}
                    @CanIgnoreReturnValue Token(String text) {}
                }
                @CheckReturnValue interface Listener {}
                @CheckReturnValue class Implicit {}
                """;
        String usage = """
                class Checkout {
                    void run() {
                        new Receipt();
                        new Receipt() {};
                        new Receipt(3).new Detail() {};
                        new Receipt.Header() {};
                        new Implicit();
                        new Token();
                        Receipt receipt = new Receipt();
                        new Token("side effect");
                        new Listener() {};
                        new Receipt(3);
                        java.util.function.Supplier<Token> factory = () -> new Token();
                        Runnable discard = () -> new Token();
                    }
                }
                """;
        assertThat(RuleTests.checkProject(new CheckReturnValueRule(),
                Map.of("Receipt.java", types, "Checkout.java", usage)))
                .extracting(Violation::line).containsExactlyInAnyOrder(3, 4, 5, 6, 7, 8, 14);
    }

    @Test
    public void doesNotAssumeAContractForMixedConstructorOverloadsOrVarargs() {
        String code = """
                class Batch {
                    @CheckReturnValue Batch(String name) {}
                    Batch(int number) {}
                    void run() { new Batch(2); }
                }
                class Log {
                    @CheckReturnValue Log(int... values) {}
                    void run() { new Log(1, 2, 3); }
                }
                """;
        assertThat(RuleTests.checkProject(new CheckReturnValueRule(), Map.of("Batch.java", code)))
                .extracting(Violation::line).containsExactly(8);
    }

    @Test
    public void distinguishesVoidFunctionalInterfacesFromSuppliersAndOverrides() {
        String code = """
                import java.util.function.*;
                @CheckReturnValue class Reader {
                    String read() { return "data"; }
                    @CanIgnoreReturnValue String reset() { return "ok"; }
                    int parse(String value) { return value.length(); }
                    Runnable rejected = this::read;
                    Runnable accepted = this::reset;
                    Supplier<String> supplier = this::read;
                    Consumer<String> callback = this::parse;
                    Function<String, Integer> parser = this::parse;
                    Runnable action = () -> read();
                    Supplier<String> factory = () -> read();
                }
                """;
        assertThat(RuleTests.checkProject(new CheckReturnValueRule(), Map.of("Reader.java", code)))
                .extracting(Violation::line).containsExactlyInAnyOrder(6, 9, 11);
    }

    @Test
    public void doesNotMistakeUserDefinedRunnableForJdkType() {
        String code = """
                interface Runnable { String run(); }
                @CheckReturnValue class Reader {
                    String read() { return "data"; }
                    Runnable factory = this::read;
                }
                """;
        assertThat(RuleTests.checkProject(new CheckReturnValueRule(), Map.of("Reader.java", code))).isEmpty();
    }

    @Test
    public void discardedEmptyConstructorIsReportedOnceAndSideEffectsArePreserved(@TempDir Path root)
            throws IOException {
        Files.writeString(root.resolve("Use.java"), """
                class Empty { Empty() {} }
                class Tracked { Tracked() { System.out.println("open"); } }
                class Startup { static { System.out.println("init"); } Startup() {} }
                class Child extends Tracked { Child() {} }
                class Checked { @CheckReturnValue Checked() {} }
                class Use {
                    void open() {
                        new Empty();
                        new Tracked();
                        new Startup();
                        new Child();
                        new Checked();
                        Empty kept = new Empty();
                    }
                }
                """);
        List<SourceFile> files = new FileSystemSourceLoader().load(root).sources();
        assertThat(new PureCallResultIgnoredRule().checkProject(files)).extracting(Violation::line).containsExactly(8);
        assertThat(new CheckReturnValueRule().checkProject(files)).extracting(Violation::line).containsExactly(12);
    }

    @Test
    public void ignoredOptionalTransformationsMustBeFreeOfObservableCalls() {
        String code = """
                import java.util.Optional;
                class Pricing {
                    int save(int value) { System.out.println(value); return value; }
                    void run(Optional<Integer> price) {
                        price.map(value -> value + 1);
                        price.map(value -> "price=" + value);
                        price.map(value -> { return -value; });
                        price.filter(value -> value > 0);
                        price.map(value -> 100 / value);
                        price.map(this::save);
                        price.map(value -> save(value));
                        price.map(value -> { save(value); return value; });
                        Optional<Integer> copy = price.map(value -> value + 1);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredResultRule(), code)).containsExactly(5, 6, 7, 8);
    }

    @Test
    public void distinguishesUsingTheExceptionFromPreservingItsCause() {
        String code = """
                import java.io.InterruptedIOException;
                class Transport {
                    void receive() throws InterruptedIOException {}
                    void run() throws Exception {
                        try { receive(); } catch (Exception ex) {
                            System.err.println(ex.toString());
                            throw new RuntimeException();
                        }
                        try { receive(); } catch (Exception unusedException) {
                            throw new RuntimeException("read");
                        }
                        try { receive(); } catch (InterruptedIOException ex) {
                            throw new InterruptedIOException();
                        }
                        try { receive(); } catch (Exception ex) { throw ex; }
                        try { receive(); } catch (Exception ex) { throw new RuntimeException("read", ex); }
                        try { receive(); } catch (InterruptedIOException ex) {
                            InterruptedIOException copy = new InterruptedIOException();
                            copy.initCause(ex);
                            throw copy;
                        }
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new LostExceptionCauseRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactly(7, 10, 13);
        assertThat(findings.getLast().message()).contains("initCause", "Повторно выбросьте");
    }
}
