package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.InvalidPageRequestRule;
import ru.akvine.zond.rules.logical.PageArgumentOrderRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class PageArgumentPrecisionTest {
    private static final String IMPORTS = """
            import org.springframework.data.domain.*;
            import static org.springframework.data.domain.PageRequest.of;
            """;
    private static final String SERVICE = IMPORTS + """
            interface Params { public int getCount(); public int getPages(); }
            class Orders {
                Params dto;
                public Pageable request(int page, int size, Pageable input) {
                    %s
                }
            }
            """;

    public static List<Violation> positions(String code) {
        return RuleTests.check(new PageArgumentOrderRule(), SERVICE.formatted(code));
    }

    public static List<Violation> bounds(String code) {
        return RuleTests.check(new InvalidPageRequestRule(), SERVICE.formatted(code));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return PageRequest.of(size,page);",
            "return of(size, page, Sort.by(\"id\"));",
            "int p=page-1; int n=Math.min(100,size); return PageRequest.of(n,p);",
            "return PageRequest.of(input.getPageSize(), input.getPageNumber());",
            "return PageRequest.of(dto.getCount(),dto.getPages());"
    })
    public void marksNameBasedSwapAsSuspicion(String code) {
        assertThat(positions(code)).singleElement().satisfies(finding ->
                assertThat(finding.confidence()).isEqualTo(Confidence.SUSPICION));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return PageRequest.of(page*size,size);",
            "return PageRequest.of(size*(page-1),size);",
            "return PageRequest.of(Math.multiplyExact(page,size),size);",
            "return PageRequest.of((int)input.getOffset(),size);",
            "return PageRequest.of(Math.toIntExact(input.getOffset()),input.getPageSize());"
    })
    public void distinguishesOffsetFromPageIndex(String code) {
        assertThat(positions(code)).singleElement().satisfies(finding ->
                assertThat(finding.confidence()).isEqualTo(Confidence.PROBABLE));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return PageRequest.of(page,size);",
            "return PageRequest.of(Math.max(0,page-1),Math.min(50,size));",
            "return PageRequest.of((int)input.getOffset(),1);",
            "return PageRequest.of((int)input.getOffset()/size,size);",
            "return PageRequest.of(size,20);",
            "return PageRequest.of(page*2,size);",
            "return PageRequest.ofSize(size);",
            "return PageRequest.of(Integer.MAX_VALUE, Integer.MAX_VALUE);",
            "return PageRequest.ofSize(1).previousOrFirst();",
            "return PageRequest.of(Integer.MAX_VALUE, 1).first().next();",
            "return PageRequest.of(Integer.MAX_VALUE, 2).previousOrFirst().next();",
            "Runnable lazy = () -> PageRequest.of(-1,0);return input;",
            "if(false){return PageRequest.of(size,page);}return input;",
            "try{return PageRequest.ofSize(0);}catch(IllegalArgumentException ex){return input;}"
    })
    public void acceptsValidOrUnevaluatedRequest(String code) {
        assertThat(positions(code)).isEmpty();
        assertThat(bounds(code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return of(-1,4);",
            "return PageRequest.of(0,0);",
            "return PageRequest.of(0,65536*65536);",
            "return PageRequest.of(0,(int)4294967296L);",
            "return PageRequest.ofSize(Math.min(1,-10));",
            "return Pageable.ofSize(Math.abs(Integer.MIN_VALUE));",
            "return input.withPage(-1);",
            "return PageRequest.of(Integer.MAX_VALUE,4).next();",
            "return PageRequest.of(Integer.MAX_VALUE-1,4).next().next();",
            "return PageRequest.ofSize(3).withPage(Integer.MAX_VALUE).next();",
            "int n=-4; n+=2; return PageRequest.ofSize(n);",
            "int n=0; return PageRequest.ofSize(n++);",
            "try{return PageRequest.of(0,0);}catch(IllegalArgumentException ex){throw ex;}"
    })
    public void reportsOnlyTheFailingOperation(String code) {
        assertThat(bounds(code)).singleElement().satisfies(finding -> {
            assertThat(finding.confidence()).isEqualTo(Confidence.CONFIRMED);
            assertThat(finding.message()).contains("IllegalArgumentException");
        });
    }

    @Test
    public void carriesBothCoordinatesAlongTheSameCallRoute() {
        String dao = IMPORTS + """
                public class DataAccess {
                    public Pageable page(int first, int second) {return PageRequest.of(first,second);}
                    public void page(String other, int second) {}
                }
                """;
        String service = IMPORTS + """
                class Api {
                    DataAccess dao;
                    public Pageable read(int page,int size) {
                        dao.page("other",0);
                        return dao.page(size,page);
                    }
                }
                """;
        PageArgumentOrderRule rule = new PageArgumentOrderRule();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths","true")));
        assertThat(RuleTests.checkProject(rule, Map.of("Api.java",service,"DataAccess.java",dao)))
                .singleElement().satisfies(finding -> assertThat(finding.steps()).hasSize(2));
        String valid = service.replace("dao.page(size,page)", "dao.page(page,size)");
        assertThat(RuleTests.checkProject(rule, Map.of("Api.java",valid,"DataAccess.java",dao))).isEmpty();
        assertThat(RuleTests.checkProject(new InvalidPageRequestRule(),
                Map.of("Api.java",service,"DataAccess.java",dao))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return delegate(n,1);",
            "int k=n; int value=k; return delegate(value,1);",
            "if(n>5){return null;}return delegate(n,1);",
            "return delegate(Math.min(25,n),1);",
            "return delegate(adjust(n),1);",
            "n++; return delegate(n,1);",
            "n+=2;return delegate(n,1);",
            "return delegate(2,n);"
    })
    public void followsValuesAcrossMethods(String code) {
        InvalidPageRequestRule rule = new InvalidPageRequestRule();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths","true")));
        assertThat(RuleTests.check(rule, routed(code))).singleElement().satisfies(finding -> {
            assertThat(finding.confidence()).isEqualTo(Confidence.PROBABLE);
            assertThat(finding.steps()).hasSize(3);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if(n<1){return null;}return delegate(n,0);",
            "if(n<1){n=1;}return delegate(n,0);",
            "if(n<0){n=0;}if(n==0){return null;}return delegate(n,0);",
            "n+=2;if(n<0){return null;}return delegate(n,1);",
            "n=10; return delegate(n,0);",
            "return delegate(Math.max(1,n),0);",
            "return delegate(n>0?n:4,1);",
            "return delegate(Math.abs(n),1);"
    })
    public void respectsGuardAndLastWrite(String code) {
        assertThat(RuleTests.check(new InvalidPageRequestRule(), routed(code))).isEmpty();
    }

    public static String routed(String code) {
        return IMPORTS + """
                class Controller {
                    public Pageable run() {return query(-4);}
                    public Pageable query(int n) { %s }
                    public int adjust(int value) {return Math.min(value,100);}
                    public Pageable delegate(int s, int p) {return PageRequest.of(p,s);}
                }
                """.formatted(code);
    }

    @Test
    public void skipsApplicationFactoriesAndCustomCursors() {
        String code = """
                class PageRequest {
                    public static PageRequest of(int page,int size){return new PageRequest();}
                    public PageRequest withPage(int index){return this;}
                    public PageRequest next(){return this;}
                }
                class Client {
                    public PageRequest read(int page, int size) {
                        PageRequest custom=PageRequest.of(Integer.MAX_VALUE,0);
                        custom.next();
                        custom.withPage(-1);
                        return PageRequest.of(size,page);
                    }
                }
                """;
        assertThat(RuleTests.check(new PageArgumentOrderRule(), code)).isEmpty();
        assertThat(RuleTests.check(new InvalidPageRequestRule(), code)).isEmpty();
    }
}
