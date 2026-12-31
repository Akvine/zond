package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.streams.AggregatesInSeparatePassesRule;

import java.util.AbstractList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class AggregatePassPrecisionTest {
    private static final String SETUP = """
            import java.util.*;
            import java.util.stream.*;
            import static java.util.Collections.min;
            import static java.util.stream.Collectors.*;
            class Row {
                int id;
                int units;
                public int units(){return units;}
                public int id(){return id;}
                public void setUnits(int value){units=value;}
                public void reset(){setUnits(0);}
            }
            class Report {
                public Object calculate(List<Row> rows, List<Row> other, int mode) {
                    List<Row> copy=rows;
                    %s
                }
                public void update(Row row){row.setUnits(3);}
                public void append(List<Row> values, boolean add){
                    if (add) {
                        values.add(new Row());
                    }
                }
            }
            """;
    private static final String FIRST = "Object a=rows.stream().mapToInt(Row::id).max();\n";
    private static final String SECOND = "\nreturn rows.stream().mapToInt(Row::units).sum();";
    private final AggregatesInSeparatePassesRule rule = new AggregatesInSeparatePassesRule();

    public static final class MeasuredList extends AbstractList<Integer> {
        private int reads;

        @Override
        public Integer get(int index) {
            reads++;
            return index;
        }

        @Override
        public int size() {
            return 128;
        }
    }

    public List<Violation> scan(String statements) {
        return RuleTests.check(rule, SETUP.formatted(statements));
    }

    @Test
    public void checksRealTraversalRatherThanCountingCallsToStream() {
        MeasuredList data = new MeasuredList();
        assertThat(data.stream().mapToInt(Integer::intValue).count()).isEqualTo(128L);
        assertThat(data.reads).isZero();
        assertThat(data.stream().collect(Collectors.counting())).isEqualTo(128L);
        assertThat(data.reads).isEqualTo(128);
        assertThat(data.stream().mapToInt(Integer::intValue).max()).hasValue(127);
        assertThat(data.reads).isEqualTo(256);
        assertThat(scan(FIRST + "return rows.stream().collect(counting());")).hasSize(1);
        assertThat(scan(FIRST + "return rows.stream().mapToInt(Row::id).count();")).isEmpty();
        rule.setTargetJava(8);
        assertThat(scan(FIRST + "return rows.stream().count();")).singleElement()
                .satisfies(issue -> assertThat(issue.message()).doesNotContain("teeing"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return Collections.min(rows, Comparator.comparingInt(Row::units));",
            "return min(rows, Comparator.comparingInt(Row::units));",
            "return Collections.unmodifiableList(rows).stream().mapToInt(Row::id).min();",
            "return copy.parallelStream().mapToDouble(Row::units).average();",
            "return rows.stream().collect(summarizingInt(Row::units));",
            "return rows.stream().mapToInt(Row::id).reduce(0,Integer::sum);",
            "return rows.stream().collect(Collectors.reducing(0,Row::id,Integer::sum));",
            "IntStream data=copy.stream().mapToInt(Row::units);return data.sum();"
    })
    public void followsRealAliasesAndReductionContracts(String second) {
        assertThat(scan(FIRST + second)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.set(0,new Row());", "copy.add(new Row());", "copy.subList(1,3).clear();",
            "Row first=copy.get(0);first.setUnits(8);", "for(Row item:copy){item.setUnits(3);}",
            "for(int i=0;i<rows.size();i++){Row row=rows.get(i);row.setUnits(i);}",
            "rows.stream().forEach(x->x.setUnits(4));", "copy.getLast().setUnits(4);",
            "rows.forEach(Row::reset);", "java.util.function.Consumer<Row> change=Row::reset;copy.forEach(change);",
            "update(copy.get(1));", "append(rows,true);", "rows=other;", "rows=new ArrayList<>(other);",
            "if(mode>0){rows.add(new Row());}else{copy.remove(0);}"
    })
    public void doesNotCombineDifferentVersions(String change) {
        assertThat(scan(FIRST + change + SECOND)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "other.add(new Row());", "for(Row row:other){row.reset();}", "append(copy,false);",
            "copy=other;", "rows=Collections.unmodifiableList(rows);", "rows.stream().peek(Row::reset);",
            "other.forEach(Row::reset);", "java.util.function.Consumer<Row> action=Row::reset;",
            "rows=other;rows=copy;", "update(other.get(0));"
    })
    public void keepsOriginalVersionWhenChangesDoNotApply(String action) {
        assertThat(scan(FIRST + action + SECOND)).hasSize(1);
    }

    @Test
    public void combinesOnlyCompatibleBranchesAndUsesConditionalConfidence() {
        assertThat(scan("if(mode>0){return rows.stream().count();}" + SECOND)).isEmpty();
        String pair = "if(mode<0){" + FIRST + "}\nif(mode>=0){" + SECOND + "}return null;";
        assertThat(scan(pair)).isEmpty();
        String guarded = FIRST + "if(mode>0){rows.add(new Row());}" + SECOND;
        assertThat(scan(guarded)).singleElement().satisfies(finding ->
                assertThat(finding.confidence()).isEqualTo(Confidence.SUSPICION));
        assertThat(scan("if(mode<=0){return null;}" + guarded)).isEmpty();
        String rebind = FIRST + "if(mode>0){rows=new ArrayList<>(other);}" + SECOND;
        assertThat(scan(rebind)).hasSize(1);
        assertThat(scan("if(mode<=0){return null;}" + rebind)).isEmpty();
    }

    @Test
    public void comparesFilterExpressionsWithoutDependingOnParameterSpelling() {
        String body = """
                Stream<Row> left=rows.stream().filter(r->r.id()>12);
                Stream<Row> right=rows.stream().filter(item->item.id()>12);
                int max=left.mapToInt(Row::units).max().orElse(0);
                return max + right.count();
                """;
        assertThat(scan(body)).hasSize(1);
        assertThat(scan(body.replace("item.id()>12","item.id()>15"))).isEmpty();
        assertThat(scan(body.replace("item.id()>12","item.units()>12"))).isEmpty();
    }

    @Test
    public void distinguishesArrayContentsAndCopies() {
        String code = """
                Row[] values=rows.toArray(Row[]::new);
                Row[] alias=values;
                Object min=Arrays.stream(values).mapToInt(Row::id).min();
                %s
                return Stream.of(alias).mapToLong(Row::units).sum();
                """;
        assertThat(scan(code.formatted(""))).hasSize(1);
        assertThat(scan(code.formatted("alias[0]=new Row();"))).isEmpty();
        assertThat(scan(code.formatted("Arrays.setAll(values,index->new Row());"))).isEmpty();
        assertThat(scan(code.formatted("System.arraycopy(other.toArray(),0,alias,0,1);"))).isEmpty();
        assertThat(scan(code.formatted("alias=values.clone();"))).isEmpty();
    }

    @Test
    public void bindsOnlyMatchingArgumentAndHonorsMutationsInsideHelpers() {
        String helper = """
                import java.util.List;
                class Stats {
                    public static Object max(List<Row> values,List<Row> extra,boolean execute) {
                        if (!execute) {
                            return null;
                        }
                        Object result=values.stream().mapToInt(Row::units).max();
                        return result;
                    }
                }
                """;
        String caller = SETUP.formatted("Object value=Stats.max(rows,other,true);" + SECOND);
        Map<String,String> files = Map.of("Report.java",caller,"Stats.java",helper);
        assertThat(RuleTests.checkProject(rule, files)).singleElement().satisfies(issue -> assertThat(issue.steps()).isNullOrEmpty());
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths","true")));
        assertThat(RuleTests.checkProject(rule, files)).singleElement().satisfies(issue -> assertThat(issue.steps()).hasSize(3));
        String write = helper.replace("return result;", "values.clear();return result;");
        assertThat(RuleTests.checkProject(rule, Map.of("Report.java",caller,"Stats.java",write))).isEmpty();
        for (String alternative : List.of("other,rows,true", "rows,other,false")) {
            String changed = caller.replace("rows,other,true",alternative);
            assertThat(RuleTests.checkProject(rule, Map.of("Report.java",changed,"Stats.java",helper))).isEmpty();
        }
    }

    @Test
    public void groupsAllSevenTotalsWithOneLocationPerPass() {
        StringBuilder body = new StringBuilder();
        for (int i=0;i<7;i++) {
            body.append("long total").append(i).append("=rows.stream().mapToLong(row->row.units()*")
                    .append(i+1).append(").sum();\n");
        }
        body.append("return total0;");
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths","true")));
        assertThat(scan(body.toString())).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("7 проходов", "накопителями");
            assertThat(finding.steps()).hasSize(7);
        });
    }

    @Test
    public void tracksOriginalRowsThroughViewsAndRecordConstructors() {
        String code = """
                import java.util.*;
                record Event(long amount, boolean paid) {}
                record Batch(List<Event> items) {}
                class Sales {
                    public Object build(List<Event> rows, List<Event> other) {
                        Batch batch = new Batch(rows);
                        List<Event> reverse = rows.reversed();
                        long first = batch.items().stream().mapToLong(Event::amount).sum();
                        %s
                    }
                }
                """;
        String next = "return reverse.stream().filter(Event::paid).count();";
        assertThat(RuleTests.check(rule, code.formatted(next))).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("Порядок обхода", "условиями"));
        for (String change : List.of("rows.clear();", "batch.items().clear();", "reverse.clear();",
                "rows.add(new Event(10,false));", "List<Event> a=rows; a.addFirst(new Event(1,true));")) {
            assertThat(RuleTests.check(rule, code.formatted(change + next))).as(change).isEmpty();
        }
        assertThat(RuleTests.check(rule, code.formatted("other.clear();" + next))).hasSize(1);
        assertThat(RuleTests.check(rule, code.formatted("return batch.items().stream().count();"))).isEmpty();
        assertThat(RuleTests.check(rule, code.formatted(next).replace("new Batch(rows)", "new Batch(other)"))).isEmpty();
        String copied = code.replace("items) {}", "items) { public Batch { items=List.copyOf(items); } }");
        assertThat(RuleTests.check(rule, copied.formatted(next))).isEmpty();
        String override = code.replace("items) {}", "items) { public List<Event> items(){ return new ArrayList<>(items); } }");
        assertThat(RuleTests.check(rule, override.formatted(next))).isEmpty();
    }

    @Test
    public void keepsSeparateFiltersWhenCombiningFullPasses() {
        String condition = "return rows.stream().filter(r->r.id()>0).mapToInt(Row::units).sum();";
        assertThat(scan(FIRST + condition)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("условиями", "накопителями").doesNotContain("summaryStatistics"));
        assertThat(scan(FIRST + condition.replace("filter", "takeWhile"))).isEmpty();
        assertThat(scan(FIRST + condition.replace("r->r.id()>0", "r->{r.reset();return true;}"))).isEmpty();
        String code = """
                import java.util.List;
                record Event(long amount, boolean paid) {}
                class Sales {
                    public long count(List<Event> rows) {
                        long paid = rows.stream().filter(Event::paid).count();
                        return paid + rows.stream().filter(e->e.amount()<0).count();
                    }
                }
                """;
        assertThat(RuleTests.check(rule, code)).hasSize(1);
        assertThat(RuleTests.check(rule, code.replace("return paid", "rows.clear(); return paid"))).isEmpty();
    }
}
