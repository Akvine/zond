package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.codesmell.MockitoMisuseRule;
import ru.akvine.zond.rules.logical.EagerMockitoSpyRule;
import ru.akvine.zond.rules.logical.MixedMockitoMatchersRule;
import ru.akvine.zond.rules.logical.MockitoAnswerTypeRule;
import ru.akvine.zond.rules.logical.MockitoCheckedExceptionRule;
import ru.akvine.zond.rules.logical.MockitoVerificationRangeRule;
import ru.akvine.zond.rules.logical.UnboxingMockitoMatcherRule;
import ru.akvine.zond.rules.logical.UncapturedMockitoArgumentRule;
import ru.akvine.zond.rules.logical.UnfinishedMockitoStubbingRule;

import static org.assertj.core.api.Assertions.assertThat;

public class MockitoContractPrecisionTest {
    private static final String IMPORTS = """
            import java.io.*;
            import org.mockito.*;
            import static org.mockito.Mockito.*;
            import static org.mockito.BDDMockito.given;
            import static org.mockito.BDDMockito.then;
            """;

    @ParameterizedTest
    @CsvSource({"boolean, Boolean, anyBoolean", "byte, Byte, anyByte", "char, Character, anyChar",
            "short, Short, anyShort", "int, Integer, anyInt", "long, Long, anyLong",
            "float, Float, anyFloat", "double, Double, anyDouble"})
    public void primitiveMatcherHasToSupplyADefaultValue(String primitive, String box, String matcher) {
        String code = """
                interface Converter { public int convert(%s value); }
                class PricingTest {
                    @Test public void setup() {
                        Converter adapter = mock(Converter.class);
                        when(adapter.convert(any())).thenReturn(2);
                        when(adapter.convert(argThat(n -> true))).thenReturn(2);
                        when(adapter.convert(nullable(%s.class))).thenReturn(3);
                        when(adapter.convert(any(%s.class))).thenReturn(4);
                        when(adapter.convert(%s())).thenReturn(5);
                    }
                }
                """;
        UnboxingMockitoMatcherRule rule = new UnboxingMockitoMatcherRule();
        assertThat(RuleTests.lines(rule, IMPORTS + code.formatted(primitive, box, box, matcher)))
                .containsExactly(10, 11);
        assertThat(RuleTests.lines(rule, IMPORTS + code.formatted(box, box, box, matcher))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"times(0)", "never()", "atLeast(0)", "atMost(2)"})
    public void noInvocationOnFreshMockCannotCaptureAValue(String mode) {
        String code = IMPORTS + """
                class PricingTest {
                    @Test public void flow() {
                        Gateway target = mock(Gateway.class);
                        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
                        ArgumentCaptor<String> alias = captor;
                        then(target).should(%s).shouldSave(alias.capture());
                        captor.getAllValues();
                        captor.getValue();
                    }
                }
                """.formatted(mode);
        assertThat(RuleTests.lines(new UncapturedMockitoArgumentRule(), code)).containsExactly(13);
        String active = code.replace("then(target)", "target.shouldSave(\"yes\"); then(target)")
                .replace("should(" + mode + ")", "should(atMost(2))");
        assertThat(RuleTests.lines(new UncapturedMockitoArgumentRule(), active)).isEmpty();
    }

    @Test
    public void captorHelperIsAnUnknownInteractionAndTheOtherCaptorIsIndependent() {
        String code = IMPORTS + """
                class PricingTest {
                    @Test public void example() {
                        ArgumentCaptor<String> one = ArgumentCaptor.forClass(String.class);
                        ArgumentCaptor<String> two = ArgumentCaptor.forClass(String.class);
                        fill(one);
                        one.getValue();
                        two.getValue();
                    }
                }
                """;
        assertThat(RuleTests.lines(new UncapturedMockitoArgumentRule(), code)).containsExactly(12);
    }

    @Test
    public void distinguishOrdinaryArgumentsFromMatchersAndCapturedValues() {
        String code = IMPORTS + """
                class OrderTest {
                    @Test public void setup() {
                        Gateway gateway = mock(Gateway.class);
                        ArgumentCaptor<String> id = ArgumentCaptor.forClass(String.class);
                        when(gateway.read(anyString(), Integer.parseInt("1"))).thenReturn(0);
                        verify(gateway).read(id.capture(), anyInt());
                        doReturn(2).when(gateway).read(anyString(), Integer.valueOf(1));
                        then(gateway).should().read(eq("tea"), eq(4));
                    }
                }
                """;
        assertThat(RuleTests.lines(new MixedMockitoMatchersRule(), code)).containsExactly(10, 12);
    }

    @Test
    public void realTargetsAndSpiesRemainDistinctThroughAliases() {
        String code = IMPORTS + """
                class OrderTest {
                    @Test public void setup() {
                        Gateway raw = new Gateway();
                        Gateway real = raw;
                        Gateway partial = spy(new Gateway());
                        Gateway writer = partial;
                        given(real.total()).willReturn(1);
                        when(writer.total()).thenReturn(2);
                        doReturn(3).when(partial).total();
                    }
                }
                """;
        assertThat(RuleTests.lines(new MockitoMisuseRule(), code)).containsExactly(12);
        assertThat(RuleTests.lines(new EagerMockitoSpyRule(), code)).containsExactly(13);
    }

    @Test
    public void distinguishSubtypesOfCheckedErrorsAndUnrelatedReturnWrappers() {
        String code = IMPORTS + """
                interface Client {
                    public int read() throws IOException;
                    public void close();
                }
                class ClientTest {
                    @Test public void setup() {
                        Client reader = mock(Client.class);
                        when(reader.read()).thenThrow(new EOFException());
                        doThrow(new IllegalArgumentException()).when(reader).close();
                        given(reader.read()).willThrow(Exception.class);
                        doThrow(IOException.class).when(reader).close();
                        doReturn((byte) 2).when(reader).read();
                        doReturn(2).when(reader).read();
                        doNothing().when(reader).read();
                    }
                }
                """;
        assertThat(RuleTests.lines(new MockitoCheckedExceptionRule(), code)).containsExactly(15, 16);
        assertThat(RuleTests.lines(new MockitoAnswerTypeRule(), code)).containsExactly(17, 19);
    }

    @Test
    public void ordinaryWhenAndLocalTimesDoNotBelongToMockito() {
        String code = """
                class DemoTest {
                    public void setup() {
                        Gateway value = new Gateway();
                        when(value.get()).thenReturn(0);
                        when(value.get());
                        times(-1);
                    }
                    public Loader when(int key) { return new Loader(key); }
                    public void times(int offset) {}
                }
                """;
        assertThat(RuleTests.lines(new MockitoMisuseRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new UnfinishedMockitoStubbingRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new MockitoVerificationRangeRule(), code)).isEmpty();
    }
}
