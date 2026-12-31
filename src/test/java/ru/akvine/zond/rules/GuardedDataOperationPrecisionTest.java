package ru.akvine.zond.rules;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import static org.assertj.core.api.Assertions.assertThat;

public class GuardedDataOperationPrecisionTest {
    private static final String REQUESTS = """
            import java.util.List;
            import org.springframework.jdbc.core.JdbcTemplate;
            import org.springframework.web.client.RestTemplate;
            class Service {
                private JdbcTemplate jdbc;
                private RestTemplate http;

                public void visit(List<Integer> ids) {
                    for (int id : ids) {
                        %s
                    }
                }

                public void load(int id, boolean enabled) {
                    if (enabled) {
                        jdbc.queryForObject("select ?", Integer.class, id);
                        http.getForObject("/items/{id}", String.class, id);
                    }
                }

                public void schedule(int id, boolean enabled) {
                    Runnable job = () -> {
                        jdbc.queryForObject("select ?", Integer.class, id);
                        http.getForObject("/items/{id}", String.class, id);
                    };
                    if (enabled) {
                        job.run();
                    }
                }

                public void use(int id, boolean first, boolean second) {
                    load(id, first);
                    load(id, second);
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "load(id, false);",
            "use(id, false, false);",
            "schedule(id, false);",
            "if (false) { load(id, true); }",
            "if (false) { http.getForObject(\"/items\", String.class); jdbc.queryForObject(\"select 1\", Long.class); }"
    })
    public void disabledPathDoesNotIssueRequests(String call) {
        String code = REQUESTS.formatted(call);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "load(id, true);",
            "schedule(id, true);",
            "use(id, false, true);",
            "use(id, true, false);",
            "use(id, id > 3, false);"
    })
    public void keepsAnAlternativePathToTheSameHelper(String call) {
        String code = REQUESTS.formatted(call);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), code)).containsExactly(10);
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), code)).containsExactly(10);
    }

    private static final String OPERATION = """
            import java.util.*;
            import org.springframework.jdbc.core.JdbcTemplate;
            import org.springframework.web.client.RestTemplate;
            class Client {
                private JdbcTemplate jdbc;
                private RestTemplate http;
                public void get(int key) {
                    jdbc.queryForObject("select ?", Integer.class, key);
                    http.getForObject("/items/{id}", String.class, key);
                }
                public void run(List<Integer> ids, List<Integer> other) {
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "if(ids.isEmpty()){ids.forEach(x->get(x));}",
            "if(ids.size()<2){ids.stream().forEach(x->get(x));}",
            "if(ids.size()>1){return;} ids.forEach(this::get);",
            "if(1>=ids.size()){for(int id:ids){get(id);}}",
            "if(ids.isEmpty()){for(int key:other){ids.forEach(x->get(x));}}",
            "if(ids.size()==1){List<Integer> alias=ids;alias.forEach(x->get(x));}"
    })
    public void respectsGuardOfActualInput(String body) {
        String code = OPERATION.formatted(body);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if(other.isEmpty()){ids.forEach(x->get(x));}",
            "if(ids.size()<=2){ids.stream().forEach(x->get(x));}",
            "if(ids.size()<=1){ids.addAll(other);ids.forEach(x->get(x));}",
            "if(ids.isEmpty()){List<Integer> view=ids.reversed();view.addAll(other);ids.forEach(x->get(x));}",
            "if(ids.size()==1){for(int key:other){ids.forEach(x->get(x));}}",
            "if(ids.size()==1){ids.stream().flatMap(k->other.stream()).forEach(x->get(x));}"
    })
    public void restoresRepetitionAfterExpansionOrInsideOuterLoop(String body) {
        String code = OPERATION.formatted(body);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), code)).hasSize(1);
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), code)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List.of(8, 7, 6, 5, 4, 3, 2, 1)",
            "java.util.stream.IntStream.range(5, 100).boxed().toList()",
            "java.util.stream.Stream.of(5, 7, 8, 9).toList()"
    })
    public void firstValueDeterminesWhetherQueryRepeats(String input) {
        String body = "for(int id : " + input + "){get(id);if(id>0){break;}}";
        String code = OPERATION.formatted(body);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), code)).isEmpty();
        String other = code.replace("id>0", "id<0");
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), other)).hasSize(1);
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), other)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for(int id:ids){get(id);if(id>0){return;}}",
            "for(int id:ids){get(id);if(id<=0){ids.size();}else{break;}}",
            "for(int id:java.util.stream.IntStream.range(3,60).map(k->-k).boxed().toList()){get(id);if(id>0){break;}}"
    })
    public void conditionalExitDescribesDependenceOnFirstElement(String body) {
        String code = OPERATION.formatted(body);
        for (Rule rule : java.util.List.of(new RepositoryCallInLoopRule(), new HttpCallInLoopRule())) {
            assertThat(RuleTests.check(rule, code)).singleElement().satisfies(issue -> {
                assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
                assertThat(issue.message()).contains("условие выхода", "первом элементе");
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for(int id:List.of(5,6,7,8,9)){if(id==5){continue;}get(id);if(id==5){break;}}",
            "for(int id:List.of(5,6,7,8,9)){get(id);id=-id;if(id>0){break;}}",
            "for(int x:other){for(int id:List.of(5,6,7,8,9)){get(id);if(id>0){break;}}}"
    })
    public void keepsRepetitionWhenFirstValueDoesNotGuaranteeSingleExecution(String body) {
        String code = OPERATION.formatted(body);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), code)).hasSize(1);
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), code)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for(int id:List.of(1,2,3,4,5,6).reversed()){get(id);if(id>5){return;}}",
            "for(int id:List.of(3,5,8,11,13,16)){if(id<4){get(id);}}",
            "for(int id:List.of(3,5,8,11,13,16)){if(id!=11){continue;}get(id);}",
            "for(int id:java.util.stream.IntStream.range(12,56).boxed().toList()){if(id<13){get(id);}}",
            "for(int id:java.util.stream.IntStream.rangeClosed(7,46).boxed().toList()){if(id>7){continue;}get(id);}",
            "for(int id:java.util.stream.Stream.of(9,8,6,0,2).toList().reversed()){get(id);if(id==2){break;}}"
    })
    public void countsFeasiblePositionsOfOrderedSequences(String body) {
        String code = OPERATION.formatted(body);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for(int id:List.of(1,2,3,4,5,6).reversed()){get(id);if(id==1){return;}}",
            "for(int id:List.of(3,5,8,11,13,3)){if(id<4){get(id);}}",
            "for(int id:List.of(3,5,8,11,13,11)){if(id!=11){continue;}get(id);}",
            "for(int id:java.util.stream.IntStream.range(12,56).boxed().toList()){if(id<14){get(id);}}",
            "for(int id:java.util.stream.IntStream.rangeClosed(1,1000000).boxed().toList()){if(id>900){get(id);}}",
            "for(int id:java.util.stream.IntStream.rangeClosed(9,13).map(k->k-8).boxed().toList()){if(id<4){get(id);}}",
            "for(int id:java.util.stream.Stream.of(7,5,4,3,2,1).toList()){if(id==7||id==3){get(id);}}"
    })
    public void countsRepeatedValuesAndKeepsUnknownOrLargeRanges(String body) {
        String code = OPERATION.formatted(body);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), code)).hasSize(1);
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), code)).hasSize(1);
    }
}
