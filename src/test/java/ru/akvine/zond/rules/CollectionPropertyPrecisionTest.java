package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.FrequencyInLoopRule;
import ru.akvine.zond.rules.performance.LinearSearchInsteadOfMapRule;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;
import ru.akvine.zond.rules.performance.StreamInLoopRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class CollectionPropertyPrecisionTest {
    private static final String SETUP = """
            import java.util.*;
            record Row(int id) {}
            record Holder(List<Row> rows) {}
            class Data {
                public List<Row> rows;
                public Data(List<Row> input){this.rows=input;}
                public List<Row> getRows(){return rows;}
                public List<Row> getSample(){return rows.subList(0,1);}
                public void setRows(List<Row> input){this.rows=input;}
            }
            class Small extends Data {
                public Small(List<Row> input){super(input);}
                public List<Row> getRows(){return List.of(rows.getFirst());}
            }
            class Child extends Data {
                public Child(List<Row> input){super(input);}
            }
            class Report {
                int hits;
                public void load(List<Row> keys, List<Row> values, Data data, Holder holder) {
                    %s
                }
                public void match(Data container, Row key){
                    container.getRows().forEach(row->{if(row.equals(key)){hits++;}});
                }
                public Data obtain(List<Row> input){return new Data(input);}
            }
            """;
    private final LinearSearchInsteadOfMapRule lookup = new LinearSearchInsteadOfMapRule();

    public List<Violation> scan(String body) {
        return RuleTests.check(lookup, SETUP.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for(Row key:keys){for(Row row:data.getRows()){if(row.id()==key.id()){hits++;}}}",
            "for(Row key:keys){data.rows.forEach(row->{if(row.equals(key)){hits++;}});}",
            "for(Row key:keys){for(int i=0;i<holder.rows().size();i++){if(holder.rows().get(i).equals(key)){hits++;}}}",
            "keys.forEach(key->{List<Row> rows=data.getRows();for(Row row:rows){if(row.equals(key)){hits++;}}});",
            "Data other=obtain(values); for(Row key:keys){for(Row row:other.getRows()){if(row.equals(key)){hits++;}}}",
            "for(Row key:keys){Data same=data;match(same,key);}",
            "for(Row key:keys){data.setRows(List.of(key));data.rows=values;match(data,key);}",
            "for(Row key:keys){data.setRows(values);match(data,key);data.rows=List.of(key);}",
            "data.rows=List.of(values.getFirst());data.setRows(values);for(Row key:keys){match(data,key);}",
            "Child child=new Child(values);for(Row key:keys){for(Row row:child.getRows()){if(row.equals(key)){hits++;}}}"
    })
    public void findsTheSameUnderlyingList(String body) {
        assertThat(scan(body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for(Row key:keys){Data fresh=new Data(List.of(key));match(fresh,key);}",
            "Data alias=data;for(Row key:keys){alias.setRows(List.of(key));match(data,key);}",
            "for(Row key:keys){data.setRows(values);data.rows=List.of(key);match(data,key);}",
            "for(Row key:keys){data.rows=List.of(key);match(data,key);data.setRows(values);}",
            "data.rows=values;data.setRows(List.of(values.getFirst()));for(Row key:keys){match(data,key);}",
            "for(Row key:keys){for(Row row:data.getSample()){if(row.equals(key)){hits++;}}}",
            "Holder own=new Holder(List.of(values.getFirst()));for(Row key:keys){for(Row r:own.rows()){if(r.equals(key)){hits++;}}}",
            "Small small=new Small(values);for(Row key:keys){for(Row row:small.getRows()){if(row.equals(key)){hits++;}}}",
            "Child small=new Child(List.of(values.getFirst()));for(Row key:keys){for(Row row:small.getRows()){if(row.equals(key)){hits++;}}}"
    })
    public void distinguishesReplacementAndSmallInputs(String body) {
        assertThat(scan(body)).isEmpty();
    }

    @Test
    public void identifiesQuadraticDuplicateCheckAndIgnoresIndexedMembership() {
        String source = SETUP.formatted("""
                data.getRows().forEach(key -> {
                    if (Collections.frequency(data.getRows(),key)>1) {
                        throw new IllegalStateException();
                    }
                });
                keys.forEach(key -> {
                    if (holder.rows().contains(key)) {
                        hits++;
                    }
                });
                """);
        assertThat(RuleTests.check(new FrequencyInLoopRule(), source)).hasSize(1);
        assertThat(RuleTests.check(new ListContainsInLoopRule(), source)).hasSize(1);
        assertThat(RuleTests.check(new ListContainsInLoopRule(),
                source.replace("record Holder(List<Row>", "record Holder(Set<Row>"))).isEmpty();
    }

    @Test
    public void resolvesTheDeclaredGetterAcrossFilesButNotTheCurrentItem() {
        Map<String, String> project = Map.of(
                "Report.java", """
                        import java.util.List;
                        class Report {
                            public void load(List<Long> keys, List<Envelope> messages, Envelope common) {
                                for (Long key : keys) {
                                    common.data().getIds().stream().filter(id -> id.equals(key)).findFirst();
                                }
                                for (Envelope message : messages) {
                                    message.data().getIds().stream().filter(id -> id.equals(message.id())).findFirst();
                                }
                            }
                        }
                        """,
                "Envelope.java", "record Envelope(Long id, Request data) {}",
                "Request.java", """
                        import java.util.List;
                        import lombok.Data;
                        @Data
                        class Request {
                            private List<Long> ids;
                        }
                        """);
        assertThat(RuleTests.checkProject(lookup, project)).extracting(Violation::line).containsExactly(5);
        assertThat(RuleTests.checkProject(new StreamInLoopRule(), project)).isEmpty();
    }

    @Test
    public void recognizesRepeatableTransformationsInExceptionalPaths() {
        String source = SETUP.formatted("""
                for(Row key:keys) {
                    try {
                        match(data,key);
                    } catch (IllegalStateException issue) {
                        data.getRows().stream().map(Row::id).toList();
                    }
                }
                """);
        assertThat(RuleTests.check(new StreamInLoopRule(), source)).hasSize(1);
    }
}
