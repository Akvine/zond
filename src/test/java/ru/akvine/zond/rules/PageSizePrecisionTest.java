package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.UnboundedPageSizeRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class PageSizePrecisionTest {
    private static final String IMPORTS = """
            import java.util.*;
            import jakarta.validation.Valid;
            import jakarta.validation.constraints.*;
            import org.hibernate.validator.constraints.Range;
            import org.springframework.data.domain.*;
            import org.springframework.web.bind.annotation.*;
            """;
    private static final String METHOD = IMPORTS + """
            @RestController class Search {
                @GetMapping public Pageable search(@RequestParam int size) {
                    %s
                }
                public int normalize(int count) {return Math.max(1,count);}
                public int clamp(int count) {return Math.min(20,count);}
                public void verify(int n) {if(n>100){throw new IllegalArgumentException();}}
                public void observe(int n) {}
            }
            """;

    public static List<Violation> scan(String code) {
        return RuleTests.check(new UnboundedPageSizeRule(), code);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return PageRequest.of(0,size);",
            "return org.springframework.data.domain.PageRequest.ofSize(size);",
            "return Pageable.ofSize(size);",
            "return PageRequest.of(0,normalize(size));",
            "int chosen=10; chosen+=size; return PageRequest.of(0,chosen);",
            "size++;return PageRequest.of(0,size);",
            "int local=size;local++;return PageRequest.of(0,local);",
            "if(size<1){return null;}return PageRequest.of(0,size);",
            "if(size>100){observe(size);} return PageRequest.of(0,size);",
            "int ignored=Math.min(size,100);return PageRequest.of(0,size);",
            "Pageable page=PageRequest.ofSize(size);size=20;return page;",
            "return PageRequest.of(0, Math.min(Integer.MAX_VALUE,size));",
            "return PageRequest.of(0,size<1?50:size);",
            "int chosen=Math.min(size,100); chosen=size;return PageRequest.of(0,chosen);"
    })
    public void followsUnboundedInputsAndRejectsIneffectiveChecks(String body) {
        assertThat(scan(METHOD.formatted(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return PageRequest.of(0,Math.clamp(size,1,100));",
            "return PageRequest.of(0,clamp(size));",
            "if(100<size){return null;}return PageRequest.of(0,size);",
            "if(size<=0||size>100){throw new IllegalArgumentException();}return PageRequest.of(0,size);",
            "boolean bad=size>100; if(bad){return null;}return Pageable.ofSize(size);",
            "if(size>0&&size<=100){return PageRequest.of(0,size);}return null;",
            "if(size>100){size=100;}return PageRequest.of(0,size);",
            "int amount=size; if(size>50){amount=50;}return PageRequest.of(0,amount);",
            "size=50; size++;return PageRequest.of(0,size);",
            "int copy=size;if(copy>100){return null;}return PageRequest.of(0,size);",
            "verify(size);return PageRequest.ofSize(size);",
            "return PageRequest.of(0,size<=100 ? size : 100);",
            "org.springframework.util.Assert.isTrue(size<=100,\"limit\");return PageRequest.of(0,size);"
    })
    public void recognizesEffectiveUpperBound(String body) {
        assertThat(scan(METHOD.formatted(body))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"@Max(200)", "@DecimalMax(\"100\")", "@Range(max=10)"})
    public void appliesCascadedConstraintToRecordComponent(String constraint) {
        String source = IMPORTS + """
                record Filter(%s int count) {}
                @RestController class Search {
                    @PostMapping public Pageable search(@RequestBody @Valid Filter input) {
                        return PageRequest.of(0,input.count());
                    }
                }
                """.formatted(constraint);
        assertThat(scan(source)).isEmpty();
        assertThat(scan(source.replace("@Valid Filter", "Filter"))).singleElement().satisfies(finding -> {
            assertThat(finding.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
            assertThat(finding.message()).contains("@Valid", "input.count");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"@Min(1)", "@Range(min=1)", "@Max(Integer.MAX_VALUE)", "@Max(value=100,groups=Admin.class)"})
    public void ignoresLowerAndInactiveBounds(String constraint) {
        String source = IMPORTS + """
                interface Admin {}
                class Filter { %s int amount; public int getCount(){return amount;} }
                @RestController class Search {
                    @PostMapping public Pageable search(@RequestBody @Valid Filter input) {
                        return PageRequest.of(0,input.getCount());
                    }
                }
                """.formatted(constraint);
        assertThat(scan(source)).hasSize(1);
    }

    @Test
    public void followsTheActualPropertyThroughConverterAndServiceContract() {
        String source = IMPORTS + """
                class Input { @Max(100) int count; int page; }
                class Query { int width; int number; }
                interface Endpoint { @PostMapping Pageable search(@RequestBody @Valid Input in); }
                @RestController class Search implements Endpoint {
                    Reader service;
                    public Pageable search(Input request) {
                        Query q=convert(request);
                        return service.list(q);
                    }
                    public Query convert(Input input) {
                        return new Query().setNumber(input.getCount()).setWidth(input.getPage());
                    }
                }
                interface Reader { Pageable list(Query q); }
                class Database implements Reader {
                    public Pageable list(Query data) {return PageRequest.of(data.getNumber(),data.getWidth());}
                }
                """;
        UnboundedPageSizeRule rule = new UnboundedPageSizeRule();
        assertThat(scan(source)).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("request.page");
            assertThat(finding.steps()).isEmpty();
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(finding -> assertThat(finding.steps()).hasSize(3));
        assertThat(scan(source.replace("setWidth(input.getPage())","setWidth(input.getCount())"))).isEmpty();
    }

    @Test
    public void recognizesNestedValidatorOnlyOnTheRightObjectBeforeReading() {
        String source = IMPORTS + """
                class Query { int count; int page; }
                class Input { Query next; }
                class Checks {
                    @org.springframework.beans.factory.annotation.Value("${page.maximum}") int max;
                    public void verify(Input dto) {
                        Objects.requireNonNull(dto);
                        if(max<dto.getNext().getCount()){
                            String detail=String.valueOf(max);
                            throw new IllegalArgumentException(detail);
                        }
                    }
                }
                @RestController class Search {
                    Checks checks;
                    @PostMapping public Pageable search(@RequestBody Input request) {
                        checks.verify(request);
                        return lookup(request);
                    }
                    public Pageable lookup(Input data) {
                        return PageRequest.of(0,data.getNext().getCount());
                    }
                }
                """;
        assertThat(scan(source)).isEmpty();
        assertThat(scan(source.replace("checks.verify(request)", "checks.verify(new Input())"))).hasSize(1);
        assertThat(scan(source.replace("dto.getNext().getCount()", "dto.getNext().getPage()"))).hasSize(1);
        assertThat(scan(source.replace("checks.verify(request);",
                "checks.verify(request);request.getNext().setCount(request.getNext().getPage());"))).hasSize(1);
    }
}
