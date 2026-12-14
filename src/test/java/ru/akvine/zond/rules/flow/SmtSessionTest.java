package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.microsoft.z3.Status;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.flow.SmtBackend.*;

class SmtSessionTest {
    @Test
    public void timeoutOnEitherSideCannotEstablishAProof() {
        for (Status other : Status.values()) {
            assertThat(Z3Backend.verdict(Status.UNKNOWN, other)).isEqualTo(Verdict.UNKNOWN);
            assertThat(Z3Backend.verdict(other, Status.UNKNOWN)).isEqualTo(Verdict.UNKNOWN);
        }
    }

    private final MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("int run(int x) { return x; }");
    private final FlowState state = new FlowState();
    private final SmtFormula.Fact test = SmtFormula.zero(StaticJavaParser.parseExpression("x & 1"), Map.of("x", "int"));

    public SmtSessionTest() {
        state.assign("x", FlowValue.number(IntegralRange.type("int")));
    }

    private static class UnknownBackend implements SmtBackend {
        int calls;
        boolean closed;
        @Override public Proof classify(Query query) { calls++; return Proof.UNKNOWN; }
        @Override public void close() { closed = true; }
    }

    @Test
    public void cacheIsSensitiveToDomainsAndBudgetIsPerMethod() {
        SmtSessionTest.UnknownBackend backend = new UnknownBackend();
        SmtOptions options = new SmtOptions(true, 100, 2, true, true, true);
        try (SmtSession session = new SmtSession(options, () -> backend)) {
            assertThat(session.prove(method, state, test)).isEqualTo(Proof.UNKNOWN);
            session.prove(method, state, test);
            assertThat(backend.calls).isEqualTo(1);
            state.assign("x", FlowValue.number(0, 3));
            session.prove(method, state, test);
            state.assign("x", FlowValue.number(4, 8));
            assertThat(session.prove(method, state, test)).isEqualTo(Proof.UNKNOWN);
            assertThat(backend.calls).isEqualTo(2);
            session.prove(method.clone(), state, test);
            assertThat(backend.calls).isEqualTo(3);
        }
        assertThat(backend.closed).isTrue();
    }

    @Test
    public void disabledSessionNeverLoadsNativeCode() {
        for (SmtOptions options : new SmtOptions[]{new SmtOptions(false, 100, 30, true, true, true),
                new SmtOptions(true, 100, 0, true, true, true)}) {
            try (SmtSession session = new SmtSession(options, () -> { throw new AssertionError(); })) {
                assertThat(session.prove(method, state, test)).isEqualTo(Proof.UNKNOWN);
            }
        }
        assertThatThrownBy(() -> new SmtOptions(true, 0, 30, true, true, true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void missingNativeLibraryDisablesOnlyCurrentScan() {
        AtomicInteger attempts = new AtomicInteger();
        try (SmtSession session = new SmtSession(SmtOptions.DEFAULT, () -> {
            attempts.incrementAndGet();
            throw new UnsatisfiedLinkError("test");
        })) {
            assertThat(session.prove(method, state, test)).isEqualTo(Proof.UNKNOWN);
            assertThat(session.prove(method, state, test)).isEqualTo(Proof.UNKNOWN);
            assertThat(attempts.get()).isEqualTo(1);
            assertThat(session.enabled()).isFalse();
        }
        try (SmtSession session = new SmtSession(SmtOptions.DEFAULT)) {
            assertThat(session.enabled()).isTrue();
        }
    }

    @Test
    public void incrementalChecksDoNotLeakAssertionsAndRespectHolesInRanges() {
        SmtOptions settings = new SmtOptions(true, 2000, 30, false, true, true);
        try (SmtSession session = new SmtSession(settings)) {
            state.assign("x", FlowValue.number(IntegralRange.of(-1, 1, false).excluding(0)));
            assertThat(session.prove(method, state, test).verdict()).isEqualTo(Verdict.NEVER);
            state.assign("x", FlowValue.number(0, 0));
            assertThat(session.prove(method, state, test).verdict()).isEqualTo(Verdict.ALWAYS);
            state.assign("x", FlowValue.number(-1, 1));
            assertThat(session.prove(method, state, test).verdict()).isEqualTo(Verdict.UNKNOWN);
        }
    }

    @Test
    public void contradictoryInputDoesNotVacuouslyProveAnError() {
        SmtOptions settings = new SmtOptions(true, 2000, 30, true, true, true);
        try (SmtSession session = new SmtSession(settings)) {
            state.assign("x", FlowValue.number(1, 1));
            state.smt = state.smt.assume(test);
            assertThat(session.prove(method, state, test).verdict()).isEqualTo(Verdict.UNKNOWN);
        }
    }
}
