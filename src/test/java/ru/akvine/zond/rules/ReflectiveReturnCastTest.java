package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.CastWithoutInstanceofRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ReflectiveReturnCastTest {
    private static final String METHOD = """
            import java.lang.reflect.Method;
            class Endpoint {
                public Object invoke(Method method, Method other, Object target) throws Exception {
                    Object result = method.invoke(target);
                    if (%s) {
                        return (String) result;
                    }
                    return null;
                }
            }
            """;

    private static final String FUNCTION = """
            import kotlin.reflect.KFunction;
            import kotlin.reflect.KType;
            import kotlin.reflect.full.KTypes;
            import kotlin.reflect.full.KCallables;
            import kotlin.reflect.full.KClassifiers;
            import kotlin.jvm.JvmClassMappingKt;
            import kotlinx.coroutines.reactor.MonoKt;
            import reactor.core.publisher.Mono;
            import org.reactivestreams.Publisher;
            class Adapter {
                private static final KType target = KClassifiers.getStarProjectedType(
                        JvmClassMappingKt.getKotlinClass(Publisher.class));
                public Object adapt(KFunction<?> fn, KFunction<?> other) {
                    Mono<Object> result = MonoKt.mono(context, (scope, continuation) -> {
                        return KCallables.callSuspendBy(fn, args, continuation);
                    }).filter(value -> value != null).onErrorMap(Wrapper.class, Wrapper::getCause);
                    KType actual = fn.getReturnType();
                    if (KTypes.isSubtypeOf(actual, target)) {
                        return result.flatMapMany((Object item) -> (Publisher<?>) item);
                    }
                    return result;
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"String.class.isAssignableFrom(method.getReturnType())",
            "method.getReturnType() == String.class", "String.class == method.getReturnType()"})
    public void verifiesTheMethodThatActuallyProducedTheValue(String check) {
        String code = METHOD.formatted(check);
        CastWithoutInstanceofRule rule = new CastWithoutInstanceofRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("method.invoke", "other.invoke"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("String.class", "Integer.class"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("java.lang.reflect.Method", "custom.Method"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("if (", "method = other; if ("))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("if (", "result = target; if ("))).hasSize(1);
    }

    @Test
    public void aPredicateAboutSubclassesDoesNotProveTheRequiredResultType() {
        String wrongDirection = METHOD.formatted("method.getReturnType().isAssignableFrom(String.class)");
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), wrongDirection)).hasSize(1);
    }

    @Test
    public void followsAReflectedFunctionThroughAnElementPreservingChain() {
        CastWithoutInstanceofRule rule = new CastWithoutInstanceofRule();
        assertThat(RuleTests.lines(rule, FUNCTION)).isEmpty();
        assertThat(RuleTests.lines(rule, FUNCTION.replace("flatMapMany", "flatMap"))).isEmpty();
        assertThat(RuleTests.lines(rule, FUNCTION.replace("fn.getReturnType()", "other.getReturnType()"))).hasSize(1);
        assertThat(RuleTests.lines(rule, FUNCTION.replace("callSuspendBy(fn", "callSuspendBy(other"))).hasSize(1);
        assertThat(RuleTests.lines(rule, FUNCTION.replace("Publisher.class", "other.Publisher.class"))).hasSize(1);
        assertThat(RuleTests.lines(rule, FUNCTION.replace("filter(value -> value != null)", "map(value -> next())"))).hasSize(1);
        assertThat(RuleTests.lines(rule, FUNCTION.replace("return KCallables", "if (early()) { return next(); } return KCallables")))
                .hasSize(1);
        assertThat(RuleTests.lines(rule, FUNCTION.replace("static final KType", "static KType"))).hasSize(1);
        assertThat(RuleTests.lines(rule, FUNCTION.replace("if (KTypes", "if (!KTypes"))).hasSize(1);
        assertThat(RuleTests.lines(rule, FUNCTION.replace("if (KTypes", "result = otherSource(); if (KTypes"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"kotlin.reflect.full.KTypes", "kotlin.reflect.full.KCallables",
            "kotlin.reflect.full.KClassifiers", "kotlin.jvm.JvmClassMappingKt", "kotlinx.coroutines.reactor.MonoKt"})
    public void namesAloneDoNotProveAFrameworkContract(String imported) {
        String custom = "application." + imported.substring(imported.lastIndexOf('.') + 1);
        String code = FUNCTION.replace(imported, custom);
        assertThat(RuleTests.lines(new CastWithoutInstanceofRule(), code)).hasSize(1);
    }
}
