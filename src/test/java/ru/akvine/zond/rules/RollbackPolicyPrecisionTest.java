package ru.akvine.zond.rules;

import lombok.SneakyThrows;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAttribute;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.TransactionalRollbackForCheckedExceptionRule;

import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.security.cert.CertificateExpiredException;
import java.sql.SQLTransientConnectionException;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class RollbackPolicyPrecisionTest {
    public record Case(String method, String attributes, Exception failure) {
    }

    public static class Policies {
        public static final String PATTERN = "java.io.FileNotFoundException";

        @Transactional(rollbackForClassName = PATTERN)
        public void constant() {
        }

        @Transactional(rollbackForClassName = "foreign.FileNotFoundException")
        public void foreignPackage() {
        }

        @Transactional(rollbackForClassName = "java.security.cert.")
        public void certificate() {
        }

        @Transactional(rollbackFor = java.sql.SQLTransientException.class)
        public void jdbc() {
        }

        @Transactional(rollbackFor = IOException.class, noRollbackFor = FileNotFoundException.class)
        public void subclass() {
        }

        @Transactional(rollbackFor = FileNotFoundException.class, noRollbackFor = FileNotFoundException.class)
        public void tie() {
        }

        @Transactional(rollbackForClassName = "Exception", noRollbackFor = FileNotFoundException.class)
        public void substring() {
        }

        @Transactional(rollbackForClassName = "java.lang.Exception", noRollbackFor = FileNotFoundException.class)
        public void rootName() {
        }

        @Transactional(rollbackForClassName = "java.sql.SQLException")
        public void sqlOnly() {
            load();
        }

        @Transactional(rollbackFor = IOException.class)
        public void io() {
            load();
        }

        @SneakyThrows(IOException.class)
        private void load() {
            throw new EOFException();
        }
    }

    public static Stream<Case> policies() {
        return Stream.of(
                new Case("constant", "rollbackForClassName = PATTERN", new FileNotFoundException()),
                new Case("foreignPackage", "rollbackForClassName = \"foreign.FileNotFoundException\"",
                        new FileNotFoundException()),
                new Case("certificate", "rollbackForClassName = \"java.security.cert.\"",
                        new CertificateExpiredException()),
                new Case("jdbc", "rollbackFor = java.sql.SQLTransientException.class",
                        new SQLTransientConnectionException()),
                new Case("subclass", "rollbackFor = IOException.class, noRollbackFor = FileNotFoundException.class",
                        new FileNotFoundException()),
                new Case("tie", "rollbackFor = FileNotFoundException.class, noRollbackFor = FileNotFoundException.class",
                        new FileNotFoundException()),
                new Case("substring", "rollbackForClassName = \"Exception\", noRollbackFor = FileNotFoundException.class",
                        new FileNotFoundException()),
                new Case("rootName", "rollbackForClassName = \"java.lang.Exception\", noRollbackFor = FileNotFoundException.class",
                        new FileNotFoundException()));
    }

    @ParameterizedTest
    @MethodSource("policies")
    public void actualSpringDecisionMatchesWarning(Case example) throws ReflectiveOperationException {
        String source = """
                import java.io.*;
                import org.springframework.transaction.annotation.Transactional;
                class Entry {
                    public static final String PATTERN = "java.io.FileNotFoundException";
                    @Transactional(%s)
                    public void execute() throws Exception { throw new %s(); }
                }
                """.formatted(example.attributes(), example.failure().getClass().getName());
        boolean rollsBack = policy(example.method()).rollbackOn(example.failure());
        List<Violation> findings = RuleTests.check(new TransactionalRollbackForCheckedExceptionRule(), source);
        assertThat(findings).hasSize(rollsBack ? 0 : 1);
    }

    @Test
    public void binaryNameOfNestedExceptionIncludesItsOwner() {
        String source = """
                package orders;
                class Service {
                    public static class Failure extends Exception {}
                    @Transactional(rollbackForClassName = "orders.Service$Failure")
                    public void handles() throws Exception { throw new Failure(); }
                    @Transactional(rollbackForClassName = "orders.Other$Failure")
                    public void ignores() throws Exception { throw new Failure(); }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalRollbackForCheckedExceptionRule(), source)).containsExactly(6);
    }

    @Test
    public void lombokKeepsOriginalClassWhenPrivateHelperHidesCheckedException() throws ReflectiveOperationException {
        for (String method : List.of("sqlOnly", "io")) {
            InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                    () -> Policies.class.getMethod(method).invoke(new Policies()));
            assertThat(failure.getCause()).isExactlyInstanceOf(EOFException.class);
            String attributes = method.equals("io") ? "rollbackFor = java.io.IOException.class"
                    : "rollbackForClassName = \"java.sql.SQLException\"";
            String source = """
                    import lombok.SneakyThrows;
                    class Entry implements Runnable {
                        @Transactional(%s)
                        public void run() { step(); }
                        private void step() { load(); }
                        @SneakyThrows(java.io.IOException.class)
                        private void load() { throw new java.io.EOFException(); }
                    }
                    """.formatted(attributes);
            List<Violation> findings = RuleTests.check(new TransactionalRollbackForCheckedExceptionRule(), source);
            boolean rollsBack = policy(method).rollbackOn(failure.getCause());
            assertThat(findings).hasSize(rollsBack ? 0 : 1);
            if (!rollsBack) {
                assertThat(findings.getFirst().message()).contains("EOFException");
            }
        }
    }

    @Test
    public void handlersAndReplacementFinallyControlWhatLeavesTheMethod() {
        String body = """
                import lombok.SneakyThrows;
                class Entry {
                    @SneakyThrows private static void load() { throw new java.io.FileNotFoundException(); }
                    @Transactional public void caught() { try { load(); } catch (Exception ex) {} }
                    @Transactional public void wrapped() {
                        try { load(); } catch (Exception ex) { throw new IllegalStateException(ex); }
                    }
                    @Transactional @SneakyThrows public void replaced() {
                        try { throw new java.io.IOException(); } finally { throw new IllegalStateException(); }
                    }
                    @Transactional @SneakyThrows public void unchecked() { throw new IllegalArgumentException(); }
                    @Transactional public Runnable deferred() { return () -> load(); }
                    @Transactional public void uncaught() { try { load(); } catch (RuntimeException ex) {} }
                    @Transactional @SneakyThrows public void rethrown() {
                        try { read(); } catch (Exception original) { throw original; }
                    }
                    private void read() throws java.io.IOException { throw new java.io.EOFException(); }
                }
                """;
        List<Violation> findings = RuleTests.check(new TransactionalRollbackForCheckedExceptionRule(), body);
        assertThat(findings).extracting(Violation::line).containsExactly(13, 14);
        assertThat(findings.getFirst().message()).contains("FileNotFoundException");
        assertThat(findings.getLast().message()).contains("EOFException");
    }

    @Test
    public void overloadsAndUnrelatedAnnotationsDoNotPropagateExceptionsByName() {
        String body = """
                class Entry {
                    @lombok.SneakyThrows private void read(int index) { throw new java.io.EOFException(); }
                    private void read(String name) {}
                    @Transactional public void safe() { read("name"); }
                    @Transactional public void atRisk() { read(1); }
                    @Transactional @foreign.SneakyThrows public void unrelated() {}
                }
                """;
        assertThat(RuleTests.lines(new TransactionalRollbackForCheckedExceptionRule(), body)).containsExactly(5);
    }

    public TransactionAttribute policy(String method) throws ReflectiveOperationException {
        AnnotationTransactionAttributeSource source = new AnnotationTransactionAttributeSource();
        TransactionAttribute decision = source.getTransactionAttribute(Policies.class.getMethod(method), Policies.class);
        assertThat(decision).isNotNull();
        return decision;
    }
}
