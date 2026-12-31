package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.CollectionModificationInForEachRule;
import ru.akvine.zond.rules.logical.CollectionViewRule;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TraversalMutationPrecisionTest {
    private static final String SETUP = """
            import java.util.*;
            import java.util.concurrent.CopyOnWriteArrayList;
            import java.util.function.*;
            import java.util.stream.*;
            class Report {
                public void check(List<Integer> values){
                    List<Integer> rows=new ArrayList<>(values);
                    List<Integer> same=rows;
                    %s
                }
            }
            """;
    private final CollectionModificationInForEachRule rule = new CollectionModificationInForEachRule();

    public List<Violation> scan(String body) {
        return RuleTests.check(rule, SETUP.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.forEach(rows::add);", "rows.stream().forEach(same::remove);",
            "Consumer<Integer> remove=same::remove;rows.forEach(remove);",
            "Consumer<Integer> edit=item->Collections.sort(rows); rows.forEach(edit);",
            "Stream<Integer> page=rows.stream();page.forEachOrdered(rows::remove);",
            "rows.subList(1,3).forEach(same::add);",
            "for(Integer row:rows){rows.subList(1,3).clear();}",
            "for(Integer row:rows){rows.listIterator().add(1);}",
            "rows.stream().peek(rows::add).filter(i->i>0).count();",
            "rows.stream().map(i->{rows.sort(null);return i;}).findFirst();",
            "for(Integer row:rows){same.addAll(List.of());}"
    })
    public void detectsCallsMadeDuringTraversal(String body) {
        assertThat(scan(body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.stream().sorted().forEach(rows::remove);", "rows.stream().peek(rows::add);",
            "rows.stream().peek(rows::add).count();","rows.forEach(values::remove);",
            "for(Integer row:rows){rows.remove(row);break;}",
            "for(Integer row:rows){rows.set(0,row);}",
            "for(Integer row:rows){Runnable action=()->same.clear();}",
            "Consumer<Integer> remove=rows::remove;values.forEach(remove);",
            "new ArrayList<>(rows).forEach(rows::remove);",
            "for(Integer row:rows){same.removeIf(i->false);}",
            "for(Integer row:rows){if(false){rows.clear();}}"
    })
    public void respectsMaterializationAliasesAndControlFlow(String body) {
        assertThat(scan(body)).isEmpty();
    }

    @Test
    public void sameSourceMayHaveADifferentIterationContract() {
        String body = SETUP.formatted("rows.forEach(rows::remove);");
        assertThat(RuleTests.check(rule,body.replace("new ArrayList<>","new CopyOnWriteArrayList<>"))).isEmpty();
        assertThat(RuleTests.check(rule,body.replace("new ArrayList<>(values)","Arrays.asList(1,2,3)"))).isEmpty();
        String operation = "rows.stream().map(i->{rows.add(i);return i;}).count();";
        rule.setTargetJava(8);
        assertThat(scan(operation)).hasSize(1);
        rule.setTargetJava(21);
        assertThat(scan(operation)).isEmpty();
    }

    @Test
    public void capacityAndVersionAreDifferentFacts() {
        String code = """
                import java.util.*;
                class Report {
                    public Object check() {
                        ArrayList<Integer> rows=new ArrayList<>(List.of(1,2,3,4));
                        List<Integer> slice=rows.subList(0,2);
                        rows.ensureCapacity(2);
                        return slice.size();
                    }
                }
                """;
        CollectionViewRule slices = new CollectionViewRule();
        assertThat(RuleTests.check(slices,code)).isEmpty();
        assertThat(RuleTests.check(slices,code.replace("ensureCapacity(2)","ensureCapacity(100)"))).hasSize(1);
        assertThat(RuleTests.check(slices,code.replace("ArrayList","Vector"))).hasSize(1);
        List<Integer> input = List.of(1,2,3,4);
        ArrayList<Integer> rows = new ArrayList<>(input);
        Vector<Integer> other = new Vector<>(input);
        List<Integer> first = rows.subList(0,2);
        List<Integer> second = other.subList(0,2);
        rows.ensureCapacity(2);
        other.ensureCapacity(2);
        assertThat(first).hasSize(2);
        assertThatThrownBy(second::size).isInstanceOf(ConcurrentModificationException.class);
    }
}
