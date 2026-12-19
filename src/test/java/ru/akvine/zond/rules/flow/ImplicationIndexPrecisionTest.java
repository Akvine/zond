package ru.akvine.zond.rules.flow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.flow.FlowState.Implication;

public class ImplicationIndexPrecisionTest {
    private static final FlowValue PRESENT = FlowValue.notNull("present", null);
    private static final FlowValue MISSING = FlowValue.nullValue("missing", null);
    private static final FlowValue UNKNOWN = FlowValue.unknown();
    private static final FlowValue TRUE = FlowValue.number(1, 1);
    private static final FlowValue FALSE = FlowValue.number(0, 0);

    @Test
    public void matchingIncludesSubjectDirectionAndTargetAndKeepsReplacementOrder() {
        ImplicationIndex index = new ImplicationIndex();
        Implication first = new Implication("source", true, "one", PRESENT);
        Implication second = new Implication("source", false, "one", MISSING);
        Implication third = new Implication("source", true, "two", PRESENT);
        Implication fourth = new Implication("other", true, "one", PRESENT);
        Implication replacement = new Implication("source", true, "one", MISSING);
        index.put(first);
        index.put(second);
        index.put(third);
        index.put(fourth);
        assertThat(index.forVariable("source")).containsExactly(first, second, third);
        index.put(replacement);
        assertThat(index.all()).containsExactly(second, third, fourth, replacement);
        assertThat(index.matching(first)).isSameAs(replacement);
        assertThat(index.forVariable("source")).containsExactly(second, third, replacement);
        assertThatThrownBy(() -> index.forVariable("source").clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    public void eachBranchDetachesOnlyItsOwnMutationsAndInvalidatesItsLookup() {
        ImplicationIndex parent = new ImplicationIndex();
        Implication common = new Implication("gate", true, "record", PRESENT);
        parent.put(common);
        ImplicationIndex copy = new ImplicationIndex();
        ImplicationIndex sibling = new ImplicationIndex();
        parent.forVariable("gate");
        copy.adopt(parent);
        sibling.adopt(copy);
        assertThat(copy.forVariable("gate")).isSameAs(parent.forVariable("gate"));
        copy.removeIf(link -> link.target().equals("other"));
        copy.removeIf(link -> link.target().equals("record"));
        parent.put(new Implication("gate", true, "record", MISSING));
        assertThat(parent.matching(common).value()).isSameAs(MISSING);
        assertThat(copy.forVariable("gate")).isEmpty();
        assertThat(sibling.forVariable("gate")).containsExactly(common);
        sibling.adopt(copy);
        assertThat(sibling.isEmpty()).isTrue();
    }

    @Test
    public void learnUsesOnlySelectedConditionAndDoesNotWeakenDefiniteFacts() {
        FlowState state = new FlowState();
        state.assign("row", UNKNOWN);
        state.implyByCondition("ok", true, "row", PRESENT);
        state.implyByCondition("ok", true, "row", UNKNOWN);
        state.implyByCondition("ok", false, "row", MISSING);
        FlowState other = state.copy();
        state.learn("ok", TRUE, Set.of());
        other.learn("ok", FALSE, Set.of());
        assertThat(state.get("row")).isSameAs(PRESENT);
        assertThat(other.get("row")).isSameAs(MISSING);
    }

    @Test
    public void reassignmentAndAdoptionDoNotLeakAcrossBranches() {
        FlowState first = new FlowState();
        first.assign("row", UNKNOWN);
        first.implyByCondition("ok", true, "row", PRESENT);
        FlowState second = new FlowState();
        second.adopt(first);
        first.assign("row", MISSING);
        first.learn("ok", TRUE, Set.of());
        second.learn("ok", TRUE, Set.of());
        assertThat(first.get("row")).isSameAs(MISSING);
        assertThat(second.get("row")).isSameAs(PRESENT);
    }

    @Test
    public void mergeMatchesLinksByIdentityEvenWithDifferentOrder() {
        FlowState first = new FlowState();
        FlowState second = new FlowState();
        for (int i = 0; i < 128; i++) {
            first.assign("v" + i, UNKNOWN);
            second.assign("v" + i, UNKNOWN);
        }
        for (int i = 0; i < 128; i++) {
            first.implyByCondition("ok" + i, true, "v" + i, PRESENT);
            int reverse = 127 - i;
            second.implyByCondition("ok" + reverse, true, "v" + reverse, PRESENT);
        }
        FlowState joined = FlowState.join(first, second);
        for (int i = 0; i < 128; i++) {
            joined.learn("ok" + i, TRUE, Set.of());
            assertThat(joined.get("v" + i)).isSameAs(PRESENT);
        }
    }
}
