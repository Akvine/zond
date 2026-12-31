package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.SortInLoopRule;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class RepeatedSortPrecisionTest {
    private static final String SETUP = """
            import java.util.*;
            import java.util.function.*;
            import static java.util.Collections.sort;
            import static java.util.Arrays.parallelSort;
            class Report {
                public void rank(List<Integer> data,List<Integer> source,Integer[] array) {
                    List<Integer> alias=data;
                    %s
                }
                public void change(List<Integer> values,int i) {
                    values.set(0,i);
                }
            }
            """;
    private final SortInLoopRule rule = new SortInLoopRule();

    public List<Violation> scan(String body) {
        return RuleTests.check(rule, SETUP.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for(int row:source){List<Integer> copy=alias;sort(copy);}",
            "source.forEach(row->java.util.Collections.sort(alias));",
            "source.stream().map(row->{alias.sort(null);return row;}).filter(i->i>0).count();",
            "Consumer<Integer> work=i->sort(data); source.forEach(work);",
            "for(int i=0;i<source.size();i++){if(i==1||i==4){data.sort(null);}}",
            "for(int i=0;i<array.length;i++){parallelSort(array,i,array.length);}",
            "for(int i=array.length;i>0;i--){Arrays.sort(array,0,i);}",
            "for(int row:source){Arrays.sort(array,1,array.length-1,Comparator.reverseOrder());}"
    })
    public void detectsOnlyRepeatedWorkOnOneInput(String body) {
        assertThat(scan(body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for(int row:source){List<Integer> copy=new ArrayList<>(data);sort(copy);}",
            "for(int row:source){alias.sort(null); break;}",
            "for(int i=0;i<source.size();i++){if(i==1){data.sort(null);}}",
            "for(int i=0;i<array.length;i++){Arrays.sort(array,0,i+1);}",
            "for(int i=0;i<array.length;i++){array[i]=0;Arrays.sort(array);}",
            "for(int i=0;i<array.length;i++){data.set(i,i);alias.sort(null);}",
            "for(int i=0;i<array.length;i++){change(data,i);alias.sort(null);}",
            "for(int i:source){Collections.shuffle(alias);data.sort(null);}",
            "for(int i:source){data.sort(i>0?Comparator.naturalOrder():Comparator.reverseOrder());}",
            "for(int i:source){data.sort((a,b)->i>0?a.compareTo(b):b.compareTo(a));}",
            "for(int i:source){List<Integer> part=data.subList(i,source.size());part.clear();data.sort(null);}",
            "for(int i:source){List<Integer> small=List.of(i);small.sort(null);}",
            "source.stream().map(i->{data.sort(null);return i;}).count();",
            "source.stream().map(i->{data.sort(null);return i;}).findFirst();",
            "Consumer<Integer> work=i->sort(data);",
            "for(int row:source){if(false){data.sort(null);}}"
    })
    public void excludesDifferentOrderingChangingContentsAndSingleInvocations(String body) {
        assertThat(scan(body)).isEmpty();
    }

    @Test
    public void honorsJavaEightTraversalAndNamedComparatorEffects() {
        String body = "source.stream().map(i->{data.sort(null);return i;}).count();";
        rule.setTargetJava(8);
        assertThat(scan(body)).hasSize(1);
        rule.setTargetJava(21);
        assertThat(scan(body)).isEmpty();
        assertThat(scan("Comparator<Integer> c=(a,b)->{source.add(a);return a.compareTo(b);};"
                + " for(int i:source){data.sort(c);}")).isEmpty();
    }

    @Test
    public void followsTheActualListAndEnabledFlagThroughTwoCalls() {
        String helper = """
                import java.util.List;
                class Ranking {
                    public static void append(List<Integer> values,int item,boolean enabled) {
                        rank(values,item,enabled);
                    }
                    public static void rank(List<Integer> out,int item,boolean active) {
                        if (active) {
                            out.add(item);
                            out.sort(null);
                        }
                    }
                }
                """;
        String caller = SETUP.formatted("source.forEach(i->Ranking.append(alias,i,true));");
        Map<String,String> files = Map.of("Report.java",caller,"Ranking.java",helper);
        assertThat(RuleTests.checkProject(rule,files)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("после каждой вставки","дубликаты");
            assertThat(issue.steps()).isNullOrEmpty();
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths","true")));
        assertThat(RuleTests.checkProject(rule,files)).singleElement().satisfies(issue -> assertThat(issue.steps()).hasSize(5));
        for (String alternate : List.of("alias,i,false","new ArrayList<>(data),i,true")) {
            Map<String,String> inactive = Map.of("Report.java",caller.replace("alias,i,true",alternate),"Ranking.java",helper);
            assertThat(RuleTests.checkProject(rule,inactive)).isEmpty();
        }
    }

    @Test
    public void sortingShrinkingRangesReallyRepeatsComparisons() {
        List<Integer> values = new ArrayList<>(IntStream.range(0,128).boxed().toList());
        Collections.shuffle(values,new Random(7));
        Integer[] items = values.toArray(Integer[]::new);
        AtomicInteger comparisons = new AtomicInteger();
        for (int i=0;i<items.length;i++) {
            java.util.Arrays.sort(items,i,items.length,(left,right)->{
                comparisons.incrementAndGet();
                return Integer.compare(left,right);
            });
            if (i==0) {
                comparisons.set(0);
            }
        }
        assertThat(items).isSorted();
        assertThat(comparisons.get()).isGreaterThan(128);
    }
}
