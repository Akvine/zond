package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.TopKSortRule;
import ru.akvine.zond.rules.streams.FilterAfterSortRule;
import ru.akvine.zond.rules.streams.SortBeforeUnorderedTerminalRule;
import ru.akvine.zond.rules.streams.SortedFindFirstRule;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class StreamOrderingPrecisionTest {
    private final SortBeforeUnorderedTerminalRule redundant = new SortBeforeUnorderedTerminalRule();
    private final FilterAfterSortRule filter = new FilterAfterSortRule();
    private final SortedFindFirstRule first = new SortedFindFirstRule();

    public static String source(String body) {
        return """
                import java.util.*;
                import java.util.stream.*;
                import java.util.function.*;
                import java.util.concurrent.atomic.AtomicInteger;
                record Row(int id, int group, double cost) {}
                class Query {
                    public Object run(List<Row> rows) {
                        Comparator<Row> byId = Comparator.comparingInt(Row::id);
                        %s
                    }
                }
                """.formatted(body);
    }

    public static String sorted(String terminal) {
        return source("return rows.stream().sorted(byId)." + terminal + ";");
    }

    @Test
    public void verifiesWhetherTheJdkActuallyInvokesTheComparator() {
        List<Integer> values = IntStream.range(0,256).map(n -> 255-n).boxed().toList();
        AtomicInteger comparisons = new AtomicInteger();
        Comparator<Integer> counting = (a,b) -> {
            comparisons.incrementAndGet();
            return Integer.compare(a,b);
        };
        assertThat(values.stream().sorted(counting).count()).isEqualTo(256);
        assertThat(comparisons.get()).isZero();
        assertThat(values.stream().filter(n -> n>1).sorted(counting).count()).isEqualTo(254);
        assertThat(comparisons.getAndSet(0)).isPositive();
        assertThat(values.parallelStream().sorted(counting).count()).isEqualTo(256);
        assertThat(comparisons.get()).isPositive();

        assertThat(RuleTests.check(redundant, sorted("count()"))).isEmpty();
        assertThat(RuleTests.check(redundant, sorted("parallel().count()"))).hasSize(1);
        assertThat(RuleTests.check(redundant, sorted("parallel().sequential().count()"))).isEmpty();
        redundant.setTargetJava(8);
        assertThat(RuleTests.check(redundant, sorted("count()"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "filter(x->x.id()>0).count()", "flatMap(Stream::of).count()", "mapToInt(Row::id).sum()",
            "mapToLong(Row::id).average()", "mapToInt(Row::id).summaryStatistics()", "mapToInt(Row::id).min()",
            "flatMapToLong(x->LongStream.of(x.id())).max()", "max(byId)", "anyMatch(x->x.id()==1)",
            "noneMatch(x->x.id()<0)", "collect(Collectors.toSet())", "collect(Collectors.toUnmodifiableSet())",
            "collect(Collectors.toCollection(HashSet::new))", "collect(Collectors.summingLong(Row::id))",
            "collect(Collectors.partitioningBy(x->x.id()>1,Collectors.counting()))",
            "collect(Collectors.groupingBy(Row::group,Collectors.mapping(Row::id,Collectors.toSet())))",
            "collect(Collectors.teeing(Collectors.counting(),Collectors.summingLong(Row::id),Long::sum))"
    })
    public void recognizesComposedUnorderedResults(String end) {
        assertThat(RuleTests.check(redundant, sorted(end))).hasSize(1);
        assertThat(RuleTests.check(filter, sorted(end))).isEmpty();
        String split = source("""
                Stream<Row> data=rows.stream();
                Stream<Row> ranked=data.sorted(byId);
                Stream<Row> same=ranked;
                return same.%s;
                """.formatted(end));
        assertThat(RuleTests.check(redundant, split)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "limit(3).collect(Collectors.toSet())", "mapToDouble(Row::cost).sum()",
            "mapToDouble(Row::cost).average()", "collect(Collectors.summingDouble(Row::cost))",
            "collect(Collectors.toCollection(LinkedHashSet::new))", "collect(Collectors.groupingBy(Row::group))",
            "collect(Collectors.groupingBy(Row::group,Collectors.mapping(Row::id,Collectors.toList())))",
            "collect(Collectors.toMap(Row::group,Row::id,(old,next)->old))",
            "min(Comparator.comparingInt(Row::group))", "max(Comparator.comparingInt(Row::group))",
            "skip(2).mapToInt(Row::id).sum()", "toList()", "map(Row::id).count()", "mapToInt(Row::id).count()"
    })
    public void avoidsOrderDependentResultsAndSkippedSorts(String end) {
        assertThat(RuleTests.check(redundant, sorted(end))).isEmpty();
    }

    @Test
    public void witnessesAnObservableChangeWhenEqualKeysKeepTheFirstRow() {
        List<String> data = List.of("zz","aa","aaa");
        Comparator<String> length = Comparator.comparingInt(String::length);
        assertThat(data.stream().min(length)).contains("zz");
        assertThat(data.stream().sorted().min(length)).contains("aa");
        assertThat(RuleTests.check(redundant, sorted("min(Comparator.comparingInt(Row::group))"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "x->groups.add(x.group())", "r->counter.getAndIncrement()<12", "r->buffer.offer(r)",
            "r->seen.putIfAbsent(r.group(),r)==null", "r->index[0]++%3==0",
            "r->{buffer.offer(r);return r.id()>0;}", "r->flags.remove(r.id())"
    })
    public void preservesVisibleWritesEvenThroughASavedPredicate(String predicate) {
        String body = """
                Set<Integer> groups=new HashSet<>(),flags=new HashSet<>();
                Map<Integer,Row> seen=new HashMap<>();
                Queue<Row> buffer=new ArrayDeque<>();
                AtomicInteger counter=new AtomicInteger();
                int[] index={0};
                Predicate<Row> test=%s;
                Stream<Row> s=rows.stream().sorted(byId);
                return s.filter(test).collect(Collectors.toSet());
                """.formatted(predicate);
        assertThat(RuleTests.check(redundant, source(body))).isEmpty();
        assertThat(RuleTests.check(filter, source(body))).isEmpty();
    }

    @Test
    public void distinguishesReadOnlyPredicateFromStatefulProjectMethod() {
        String action = "return rows.stream().sorted(byId).filter(Decisions::include).toList();";
        String helper = """
                class Decisions {
                    static Set<Integer> keys=new HashSet<>();
                    public static boolean include(Row value) {return keys.add(value.id());}
                }
                """;
        Map<String,String> files = Map.of("Query.java",source(action),"Decisions.java",helper);
        assertThat(RuleTests.checkProject(filter, files)).isEmpty();
        Map<String,String> pure = Map.of("Query.java",source(action),"Decisions.java",helper.replace("keys.add","keys.contains"));
        assertThat(RuleTests.checkProject(filter, pure)).hasSize(1);
    }

    @Test
    public void doesNotInferSideEffectsFromVariableNames() {
        String action = """
                int lastIndex=4;
                Stream<Row> ranked=rows.stream().sorted(byId);
                return ranked.filter(row -> row.id() > lastIndex).toList();
                """;
        assertThat(RuleTests.check(filter, source(action))).hasSize(1);
        assertThat(RuleTests.check(filter, source(action.replace("row.id() > lastIndex","true")))).isEmpty();
        assertThat(RuleTests.check(filter, source(action.replace("ranked.filter","ranked.limit(3).filter")))).isEmpty();
    }

    @Test
    public void singleWinnerIsDistinctFromABoundedPrefix() {
        String query = source("""
                Stream<Row> ranked=rows.stream().sorted(byId);
                Stream<Row> result=ranked;
                return result.parallel().sequential().findFirst();
                """);
        assertThat(RuleTests.check(first, query)).hasSize(1);
        assertThat(RuleTests.check(new TopKSortRule(), query)).isEmpty();
        assertThat(RuleTests.check(first, query.replace("stream()", "stream().limit(1)"))).isEmpty();
        assertThat(RuleTests.check(first, query.replace(".findFirst()", ".skip(5).findFirst()"))).isEmpty();
    }

    @Test
    public void excludesUnusedPipelinesAndNonJdkOperations() {
        String custom = """
                class Stream {
                    public Stream sorted(){return this;}
                    public long count(){return 0;}
                    public Object findFirst(){return null;}
                }
                class Query {
                    public Object run(Stream rows) {
                        rows.sorted().count();
                        return rows.sorted().findFirst();
                    }
                }
                """;
        assertThat(RuleTests.check(first, custom)).isEmpty();
        assertThat(RuleTests.check(redundant, custom)).isEmpty();
        String unused = source("Stream<Row> result=rows.stream().sorted(byId).filter(x -> x.id()>0); return null;");
        assertThat(RuleTests.check(filter, unused)).isEmpty();
    }

    @Test
    public void changingComparatorAfterCreatingPipelineCanChangeWhichTiedElementSurvives() {
        String body = """
                Comparator<Row> compare=byId;
                Stream<Row> ranked=rows.stream().sorted(compare);
                compare=Comparator.comparingInt(Row::group);
                return ranked.max(compare);
                """;
        assertThat(RuleTests.check(redundant, source(body))).isEmpty();
    }
}
