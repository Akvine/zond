package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.flow.FlowState;
import ru.akvine.zond.rules.flow.FlowValue;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class FlowReadCopyPrecisionTest {
    @Test
    public void ambiguousFactsDoNotSelectAnArbitraryTargetOrThrow() {
        FlowState state = new FlowState();
        FlowValue total = FlowValue.number(2, 5);
        state.assign("amount", total);
        state.rememberReadCopy("cart.total", "amount");
        assertThat(state.readCopy("cart.total")).isEqualTo(total);
        state.learn("cart.total#copy", FlowValue.unknown(), Set.of());
        assertThat(state.readCopy("cart.total")).isNull();
        state.learn("cart.total#copy", FlowValue.unknown(), Set.of("amount", "other"));
        assertThat(state.readCopy("cart.total")).isNull();
    }
}
