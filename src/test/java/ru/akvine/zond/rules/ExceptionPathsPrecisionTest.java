package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;

public class ExceptionPathsPrecisionTest {
    private final Rule rule = new LostExceptionCauseRule();

    @Test
    public void finallyCanLogTheOriginalOrSupersedeThePendingThrow() {
        String source = """
                class Service {
                    public void run(boolean enabled) {
                        try {
                            read();
                        } catch (Exception ex) {
                            try {
                                throw new IllegalStateException();
                            } finally {
                                log.error("failed", ex);
                            }
                        }
                    }
                }
                """;
        String log = "log.error(\"failed\", ex);";
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace(log, "if (enabled) { " + log + " }"))).containsExactly(7);
        assertThat(RuleTests.lines(rule, source.replace(log, "return;"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace(log, "throw new RuntimeException(ex);"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace(log, "throw new RuntimeException();"))).containsExactly(9);
    }

    @Test
    public void finallyCanAttachTheCauseToAnAliasOfTheEscapingObject() {
        String source = """
                class Service {
                    public void run() {
                        try {
                            read();
                        } catch (Exception ex) {
                            RuntimeException failure = new RuntimeException();
                            Throwable alias = failure;
                            try {
                                throw failure;
                            } finally {
                                alias.initCause(ex);
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("alias = failure", "alias = new RuntimeException()")))
                .containsExactly(9);
        assertThat(RuleTests.lines(rule, source.replace("alias.initCause", "alias.addSuppressed"))).isEmpty();
    }

    @Test
    public void constructorMustActuallyForwardTheThrowableToItsSuperclass() {
        String source = """
                class Service {
                    static class Failure extends RuntimeException {
                        public Failure(String message, Throwable cause) {
                            super(message, cause);
                        }
                    }
                    public void run() {
                        try {
                            read();
                        } catch (Exception ex) {
                            throw new Failure("io", ex);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("super(message, cause)", "super(message)"))).containsExactly(11);
        assertThat(RuleTests.lines(rule, source.replace("super(message, cause)", "super(cause.getMessage())")))
                .containsExactly(11);
        assertThat(RuleTests.lines(rule, source.replace("super(message, cause)", "super(cause)"))).isEmpty();
    }

    @Test
    public void simpleFactoriesFollowArgumentsAndDoNotConflateCallSites() {
        String source = """
                class Service {
                    public static RuntimeException wrap(Throwable t) {
                        return new IllegalStateException(t.getMessage());
                    }
                    public void run() {
                        try {
                            read();
                        } catch (Exception ex) {
                            Throwable cause = ex;
                            RuntimeException a = Service.wrap(cause);
                            RuntimeException b = Service.wrap(cause);
                            a.initCause(ex);
                            throw b;
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(13);
        assertThat(RuleTests.lines(rule, source.replace("throw b;", "throw a;"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("t.getMessage()", "t").replace("a.initCause(ex);", "")))
                .isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("new IllegalStateException(t.getMessage())", "wrap(t)")))
                .isEmpty();
    }

    @Test
    public void onlyExceptionsLeavingTheHandlerBelongToIt() {
        String source = """
                class Service {
                    public void run() {
                        try {
                            read();
                        } catch (Exception ex) {
                            Runnable deferred = () -> { throw new IllegalStateException(); };
                            try {
                                throw new IllegalArgumentException();
                            } catch (IllegalArgumentException nested) {
                                log.error("handled", nested);
                            }
                            throw new IllegalStateException();
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(12);
        assertThat(RuleTests.lines(rule, source.replace("new IllegalStateException();", "new IllegalStateException(ex);")))
                .isEmpty();
    }

    @Test
    public void directFactoryCanReturnALocalAliasOrAttachTheCauseBeforeReturn() {
        String source = """
                class Service {
                    public static RuntimeException wrap(Throwable t) {
                        RuntimeException failure = new RuntimeException(t.getMessage());
                        RuntimeException alias = failure;
                        alias.initCause(t);
                        return failure;
                    }
                    public void run() {
                        try {
                            read();
                        } catch (Exception ex) {
                            throw wrap(ex);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("alias.initCause(t);", ""))).containsExactly(12);
        assertThat(RuleTests.lines(rule, source.replace("alias = failure", "alias = new RuntimeException()")))
                .containsExactly(12);
    }

    @Test
    public void breakMustLeaveFinallyToOverrideAnException() {
        String source = """
                class Service {
                    public void run() {
                        try {
                            read();
                        } catch (Exception ex) {
                            while (true) {
                                try {
                                    throw new RuntimeException();
                                } finally {
                                    break;
                                }
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("break;", "while (true) { break; }"))).containsExactly(8);
    }

    @Test
    public void reassigningTheOriginalNameDoesNotChangeTheSavedAlias() {
        String source = """
                class Service {
                    public void run() {
                        try {
                            read();
                        } catch (Exception ex) {
                            Exception saved = ex;
                            ex = new IllegalArgumentException();
                            throw new RuntimeException(saved);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("RuntimeException(saved)", "RuntimeException(ex)")))
                .containsExactly(8);
    }
}
