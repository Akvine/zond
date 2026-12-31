package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.UnboundedInClauseRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class InListRequestPrecisionTest {
    private static final String IMPORTS = """
            import java.util.*;
            import jakarta.validation.Valid;
            import jakarta.validation.constraints.Size;
            import org.springframework.beans.factory.annotation.Value;
            import org.springframework.util.CollectionUtils;
            import org.springframework.validation.annotation.Validated;
            import org.springframework.web.bind.annotation.*;
            interface ItemRepository extends JpaRepository<Item, Long> {
                List<Long> findIds();
            }
            """;
    private static final String VALIDATION = IMPORTS + """
            record Filter(List<Long> keys, List<Long> other, int clientLimit) {}
            record Criteria(List<Long> ids) {}
            class Configuration {
                private final Properties config;
                public String read(String key) {return config.getProperty(key);}
                public int parse(String key) {String raw=read(key);return Integer.valueOf(raw);}
                public int fromServer() {return parse("window");}
                public int fromInput(Filter filter) {return filter.clientLimit();}
            }
            class Validator {
                private Configuration config;
                private ItemRepository repo;
                @Value("${query.max}") private int maximum;
                public void verify(Filter input) {check(input.keys(),input);}
                public void check(List<Long> ids, Filter dto) {
                    %s
                }
            }
            @RestController class Search {
                private Validator validator;
                private ItemRepository repo;
                @PostMapping public void receive(@RequestBody Filter body) {
                    validator.verify(body);
                    submit(convert(body));
                }
                public Criteria convert(Filter input) {return new Criteria(input.keys());}
                public void submit(Criteria query) {repo.findAllById(query.ids());}
            }
            """;

    public static List<Violation> scan(String code) {
        return RuleTests.check(new UnboundedInClauseRule(), code);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if(ids.size()>maximum){throw new IllegalArgumentException();}",
            "if(ids!=null && ids.size()>8){throw new IllegalArgumentException();}",
            "if(!CollectionUtils.isEmpty(ids) && ids.size()>maximum){throw new IllegalArgumentException();}",
            "if(!ids.isEmpty()){if(config.fromServer()<ids.size()){throw new IllegalArgumentException();}}",
            "if(ids.size()>Integer.parseInt(System.getProperty(\"max.size\",\"8\"))){throw new IllegalArgumentException();}",
            "ids.clear();"
    })
    public void verifiesThatTheGuardAppliesToTheSelectedField(String check) {
        String source = VALIDATION.formatted(check);
        assertThat(scan(source)).isEmpty();
        assertThat(scan(source.replace("check(input.keys()", "check(input.other()"))).hasSize(1);
        assertThat(scan(source.replace("validator.verify(body);",
                "validator.verify(body);body.keys().addAll(repo.findIds());"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if(ids.size()>config.fromInput(dto)){throw new IllegalArgumentException();}",
            "if(ids.size()>ids.size()){throw new IllegalArgumentException();}",
            "if(ids.size()<1){throw new IllegalArgumentException();}",
            "if(dto.clientLimit()==8){return;} if(ids.size()>8){throw new IllegalArgumentException();}",
            "if(dto.clientLimit()==8 && ids.size()>8){throw new IllegalArgumentException();}",
            "if(ids.size()>8){throw new IllegalArgumentException();} ids.addAll(repo.findIds());",
            "if(ids.isEmpty()){if(ids.size()>8){throw new IllegalArgumentException();}}"
    })
    public void keepsFindingsForAdvisoryAndBypassableChecks(String check) {
        assertThat(scan(VALIDATION.formatted(check))).hasSize(1);
    }

    @Test
    public void followsGroupsAndCascadeThroughTheDeclaredApi() {
        String source = IMPORTS + """
                interface Export {}
                record Query(@Size(max=10,groups=Export.class) List<Long> keys, @Size(max=10) List<Long> other) {}
                record Input(@Valid Query query) {}
                interface Api {
                    @PostMapping void submit(@Validated(Export.class) @RequestBody Input input);
                }
                @RestController class Controller implements Api {
                    private ItemRepository repo;
                    @Override public void submit(Input value) {
                        repo.findAllById(value.query().keys());
                    }
                }
                """;
        assertThat(scan(source)).isEmpty();
        assertThat(scan(source.replace("@Valid Query", "Query"))).hasSize(1);
        assertThat(scan(source.replace("@Validated(Export.class)", "@Valid"))).hasSize(1);
        assertThat(scan(source.replace("keys()", "other()"))).hasSize(1);
    }

    @Test
    public void ignoresUnrelatedSizeAnnotationAndInternalArguments() {
        String source = IMPORTS + """
                record Request(@Size(max=100) String message, List<String> keys) {}
                @RestController class Controller {
                    private ItemRepository repo;
                    @PostMapping public void receive(@Valid @RequestBody Request input) {
                        repo.findAllById(input.keys());
                    }
                }
                """;
        assertThat(scan(source)).hasSize(1);
        assertThat(scan(source.replace("@RequestBody", "@SessionAttribute"))).isEmpty();
        assertThat(scan(source.replace("List<String> keys", "@Size(max=20) List<String> keys"))).isEmpty();
        assertThat(scan(source.replace("List<String> keys", "@example.Size(max=20) List<String> keys"))).hasSize(1);
    }
}
