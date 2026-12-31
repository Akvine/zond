package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.LinearSearchInsteadOfMapRule;
import ru.akvine.zond.rules.performance.StreamInLoopRule;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class LookupExecutionPrecisionTest {
    private static final String SETUP = """
            import java.util.*;
            import java.util.function.*;
            import static java.util.Objects.equals;
            record Row(int id, String code) {}
            class Report {
                int hits;
                public void match(List<Row> rows, List<Row> keys) {
                    %s
                }
                public void find(List<Row> data, Row key, boolean active) {
                    if (!active) {
                        return;
                    }
                    data.forEach(item -> {
                        if (!Objects.equals(item, key)) {
                            return;
                        }
                        hits++;
                    });
                }
                public void lookup(Row value, List<Row> source, boolean enabled){
                    find(source, value, enabled);
                }
            }
            """;
    private final LinearSearchInsteadOfMapRule rule = new LinearSearchInsteadOfMapRule();

    public List<Violation> scan(String statement) {
        return RuleTests.check(rule, SETUP.formatted(statement));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for(Row item:rows){if(item.equals(key)){hits++;}}",
            "for(Row item:rows){if(key.equals(item)){hits++;break;}}",
            "for(Row value:rows){Row copy=value;if(copy==null){continue;}if(copy.id()==key.id()){hits++;}}",
            "for(Row item:rows){if(Objects.isNull(item)){continue;}if(!Objects.equals(item,key)){continue;}hits++;}",
            "Iterator<Row> it=rows.iterator();while(it.hasNext()){Row item=it.next();if(item.equals(key)){hits++;}}",
            "ListIterator<Row> it=rows.listIterator();while(it.hasNext()){if(it.next().equals(key)){hits++;}}",
            "rows.forEach(item->{if(!Objects.equals(item,key)){return;}hits++;});",
            "List<Row> local=rows; local.forEach(item->{if(item.id()==key.id()){hits++;}});",
            "for(int i=0;i<rows.size();i++){if(rows.get(i).equals(key)){hits++;}}",
            "for(Row item:rows){if(0==Integer.compare(item.id(),key.id())){hits++;}}",
            "for(Row item:rows){if(item.code().compareToIgnoreCase(key.code())!=0){continue;}hits++;}",
            "List<Row> other=rows; lookup(key,other,true);",
            "find(rows,key,false);find(rows,key,true);"
    })
    public void recognizesQuadraticLookup(String search) {
        assertThat(scan("for(Row key:keys){" + search + "}")).singleElement()
                .satisfies(finding -> assertThat(finding.message()).contains("O(N×M)"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for(Row key:keys){find(rows,key,false);lookup(key,rows,false);}",
            "for(Row key:keys){if(false){find(rows,key,true);}}",
            "for(Row key:keys){List<Row> single=List.of(key);lookup(key,single,true);}",
            "for(Row key:keys){for(int i=0;i<rows.size();i++){if(rows.get(i).equals(key)){hits++;}}break;}",
            "Iterator<Row> it=rows.iterator();for(Row key:keys){while(it.hasNext()){if(it.next().equals(key)){hits++;}}}",
            "for(Row key:keys){for(Row item:rows){if(item.equals(key)){hits++;}else{hits--;}}}",
            "for(Row key:keys){for(Row item:rows){if(item.equals(key)){continue;}hits++;}}",
            "for(Row key:keys){for(Row item:rows){if(item.code().compareTo(key.code())>0){hits++;}}}",
            "for(Row key:keys){rows.stream().filter(item->item.equals(key)).limit(0).toList();}",
            "for(Row key:keys){Runnable saved=()->find(rows,key,true);}",
            "for(int i=0;i<keys.size();i++){if(i==2){find(rows,keys.get(i),true);}}",
            "boolean done=false;for(Row key:keys){if(!done){for(Row r:rows){if(r.equals(key)){hits++;}}done=true;}}",
            "int state=0;for(Row key:keys){if(state==0){lookup(key,rows,true);state++;}}",
            "long state=0;for(Row key:keys){if(state!=0){continue;}lookup(key,rows,true);state-=1;}",
            "int call=0;for(Row key:keys){if(call==0){++call;Iterator<Row> it=rows.iterator();"
                    + "while(it.hasNext()){if(it.next().equals(key)){hits++;}}}}"
    })
    public void excludesSinglePassesAndOtherComparisons(String statement) {
        assertThat(scan(statement)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if(mode==0){find(rows,key,true);mode++;}mode=0;",
            "if(mode==0){find(rows,key,true);mode+=4294967296L;}",
            "if(mode==0){find(rows,key,true);if(key.id()>1){mode++;}}",
            "if(mode==0){find(rows,key,true);mode++;mode--;}",
            "if(mode==0){find(rows,key,true);mode=0;}",
            "if(mode==0||key.id()>0){find(rows,key,true);mode++;}",
            "if(mode==0){for(Row r:rows){if(r.equals(key)){continue outer;}}mode++;}"
    })
    public void requiresAChangeOnEveryPath(String body) {
        String source = "int mode=0;outer:for(Row key:keys){" + body + "}";
        assertThat(scan(source)).hasSize(1);
    }

    @Test
    public void savedCallbacksMustActuallyRunForManyElements() {
        String task = "Consumer<Row> work=key->lookup(key,rows,true);";
        assertThat(scan(task + "keys.forEach(work);")).hasSize(1);
        assertThat(scan(task + "for(Row key:keys){work.accept(key);}")).hasSize(1);
        assertThat(scan(task + "keys.stream().peek(work).toList();")).hasSize(1);
        assertThat(scan(task + "keys.stream().peek(work).count();")).isEmpty();
        assertThat(scan(task + "keys.stream().peek(work).findFirst();")).isEmpty();
        assertThat(scan(task + "List.of(keys.getFirst()).forEach(work);")).isEmpty();
        assertThat(scan(task)).isEmpty();
    }

    @Test
    public void includesConstructorCallsAndPreservesTheActualBooleanBinding() {
        String source = SETUP.formatted("").replace("public void match", "public Report")
                .replace("public Report(List<Row> rows, List<Row> keys) {", """
                        public Report(List<Row> rows, List<Row> keys) {
                            for (Row key:keys) {
                                lookup(key,rows,false);
                                lookup(key,rows,true);
                            }
                        """);
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(result ->
                assertThat(source.lines().toList().get(result.line() - 1)).contains("rows,true"));
    }

    @Test
    public void avoidsDuplicateStreamWarningsAndRedactsArguments() {
        String source = SETUP.formatted("""
                for (Row key:keys) {
                    rows.stream().anyMatch(row -> row.equals(key));
                    rows.stream().filter(row -> row.code().equals(key.code().replace("private-value","x"))).toList();
                }
                """);
        assertThat(RuleTests.check(rule, source)).hasSize(2).allSatisfy(found ->
                assertThat(found.message()).doesNotContain("private-value"));
        assertThat(RuleTests.check(new StreamInLoopRule(), source)).isEmpty();
    }

    @Test
    public void preservesOrderingSemanticsWhenComparingKeys() {
        List<BigDecimal> values = List.of(new BigDecimal("2.0"), new BigDecimal("2.00"));
        assertThat(new TreeSet<>(values)).hasSize(1);
        assertThat(new HashSet<>(values)).hasSize(2);
        String source = """
                import java.util.List;
                import java.math.BigDecimal;
                class Invoice {
                    public void reconcile(List<BigDecimal> prices, List<BigDecimal> amounts) {
                        for (BigDecimal price : prices) {
                            for (BigDecimal amount : amounts) {
                                if (price.compareTo(amount) == 0) {
                                    use(amount);
                                }
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.check(rule, source)).singleElement()
                .satisfies(found -> assertThat(found.message()).contains("TreeMap", "compareTo"));
        assertThat(scan("for(Row key:keys){for(Row r:rows){if(r.code().equalsIgnoreCase(key.code())){hits++;}}}"))
                .singleElement().satisfies(found -> assertThat(found.message()).contains("CASE_INSENSITIVE_ORDER"));
    }

    @Test
    public void iteratorLifetimeChangesMeasuredCost() {
        assertThat(comparisons(64, true)).isEqualTo(64 * 64);
        assertThat(comparisons(64, false)).isEqualTo(64);
    }

    public int comparisons(int size, boolean restart) {
        List<Integer> data = IntStream.range(0, size).boxed().toList();
        Iterator<Integer> it = data.iterator();
        int comparisons = 0;
        for (Integer key : data) {
            if (restart) {
                it = data.iterator();
            }
            while (it.hasNext()) {
                comparisons++;
                if (it.next().equals(-1 - key)) {
                    break;
                }
            }
        }
        return comparisons;
    }
}
