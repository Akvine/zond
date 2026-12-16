package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.IncompatibleTypesRule;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringCollectionAccuracyTest {
    private final IncompatibleTypesRule rule = new IncompatibleTypesRule();

    @Test
    public void preservesExplicitPositionsForTheSameList() {
        assertThat(RuleTests.lines(rule, """
                import java.util.List;
                class Jobs {
                    public void trim(List<Integer> items, List<Integer> other, int value) {
                        items.remove(items.size() - 1);
                        items.remove(items.size() / 2);
                        items.remove(items.indexOf(5));
                        int last = items.size() - 1;
                        items.remove(last);
                        items.remove(value);
                        items.remove(Integer.valueOf(value));
                        items.contains(5L);
                    }
                }
                """)).containsExactly(9, 11);
    }

    @Test
    public void checksReceiverIdentityAndKeepsAmbiguousRemovals() {
        assertThat(RuleTests.lines(rule, """
                import java.util.List;
                class Jobs {
                    public void trim(List<Integer> items, List<Integer> other) {
                        int position = other.size() - 1;
                        items.remove(position);
                        int changed = items.size() - 1;
                        changed = 0;
                        items.remove(changed);
                    }
                }
                """)).containsExactly(5, 8);
    }

    @Test
    public void recognizesDocumentedFactorySentinelsOnlyWhenConvertedToNull() {
        assertThat(RuleTests.lines(rule, """
                class FactoryAdapter {
                    public Object read(boolean useDefault) {
                        Object bean = useDefault ? factory.get() : factory.lookup();
                        // Detect the NullBean through its equals(null) contract
                        return bean.equals(null) ? null : bean;
                    }
                    public Object load() {
                        Object value = getTarget();
                        if (value.equals(null)) {
                            // NullObject returned by target provider
                            return null;
                        }
                        return value;
                    }
                    public Object resolve() {
                        Object result = source.get();
                        // Translate the null sentinel
                        if (result.equals(null)) { result = null; }
                        return result;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void markerAloneAndOrdinaryFactoryCallsDoNotHideErrors() {
        assertThat(RuleTests.lines(rule, """
                class FactoryAdapter {
                    public Object convert(Object input) {
                        // NullBean
                        if (input.equals(null)) { return null; }
                        Object result = factory.lookup();
                        if (result.equals(null)) { return null; }
                        String title = factory.name();
                        // NullBean
                        if (title.equals(null)) { return null; }
                        Object target = target();
                        // NullBean
                        if (target.equals(null)) { log(); }
                        return target;
                    }
                }
                """)).containsExactly(4, 6, 9, 12);
    }
}
