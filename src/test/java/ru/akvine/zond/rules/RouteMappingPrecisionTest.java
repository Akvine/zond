package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.OptionalAsFieldOrParameterRule;
import ru.akvine.zond.rules.logical.DuplicateEndpointRule;
import ru.akvine.zond.rules.logical.OptionalPrimitiveParameterRule;
import ru.akvine.zond.rules.logical.PathVariableMismatchRule;
import ru.akvine.zond.rules.security.RequestMappingWithoutMethodRule;
import ru.akvine.zond.rules.support.routes.RouteConstraint;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RouteMappingPrecisionTest {
    private List<Violation> clashes(String left, String right) {
        return RuleTests.check(new DuplicateEndpointRule(), """
                import org.springframework.web.bind.annotation.*;
                @RestController
                @RequestMapping("/v1")
                class Controller {
                    %s public String one() { return "a"; }
                    %s public String two() { return "b"; }
                }
                """.formatted(left, right));
    }

    private String handler(String routes, String argument) {
        return """
                import org.springframework.web.bind.annotation.*;
                import java.util.*;
                @RestController @RequestMapping("/base")
                class Endpoint {
                    @GetMapping(%s)
                    public String item(%s) { return "ok"; }
                }
                """.formatted(routes, argument);
    }

    @Test
    public void repeatedRegistrationAndAmbiguousDispatchAreDifferentProblems() {
        String get = "@GetMapping(path=\"/a\", produces=\"application/json\")";
        assertThat(clashes(get, "@GetMapping(value=\"a\", headers=\"Accept=application/json\")"))
                .singleElement().extracting(Violation::message).asString().contains("при запуске");
        assertThat(clashes("@GetMapping(\"/{name}\")", "@GetMapping(\"/{key}\")"))
                .singleElement().extracting(Violation::message).asString().contains("во время запроса");
        assertThat(clashes(get, "@GetMapping(value=\"a\", produces=\"application/xml\")")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"a/", "/a/", "//a", "{id:[0-9]+}", "a/{tail}"})
    public void keepDifferentLiteralsAndPathSpecificity(String alternative) {
        assertThat(clashes("@GetMapping(\"/a\")", "@GetMapping(\"" + alternative + "\")")).isEmpty();
    }

    @Test
    public void servletConditionsNeedASharedRequestAndEqualPriority() {
        String first = "@GetMapping(params=\"type=order\")";
        assertThat(clashes(first, "@GetMapping(params=\"state=sent\")")).hasSize(1);
        assertThat(clashes(first, "@GetMapping(params=\"!type\")")).isEmpty();
        assertThat(clashes(first, "@GetMapping(params=\"type!=order\")")).isEmpty();
        assertThat(clashes(first, "@GetMapping(params=\"type=invoice\")")).isEmpty();
        assertThat(clashes(first, "@GetMapping(params=\"state\")")).isEmpty();
        assertThat(clashes("@GetMapping(headers=\"X-Mode=request\")", "@GetMapping(headers=\"x-mode=request\")"))
                .hasSize(1);
        assertThat(clashes("@GetMapping(headers=\"X-Mode=request\")", "@GetMapping(headers=\"x-mode=reply\")"))
                .isEmpty();
        assertThat(clashes("@GetMapping(headers=\"X-Id\")", "@GetMapping(headers=\"X-Trace\")")).hasSize(1);
        assertThat(clashes("@PostMapping", "@RequestMapping(method={RequestMethod.GET, RequestMethod.POST})"))
                .hasSize(1);
        assertThat(clashes("@PostMapping", "@RequestMapping")).isEmpty();
    }

    @Test
    public void compareVersionConditionsWithDefaultParserOnly() {
        String left = "@GetMapping(version=\"v1.0\")";
        assertThat(clashes(left, "@GetMapping(version=\"01.0.0\")")).hasSize(1);
        assertThat(clashes(left, "@GetMapping(version=\"1+\")")).hasSize(1);
        assertThat(clashes(left, "@GetMapping(version=\"2\")")).isEmpty();
        assertThat(clashes(left, "@GetMapping")).isEmpty();
        assertThat(RuleTests.lines(new DuplicateEndpointRule(), """
                @RestController class Service {
                    @GetMapping(version="1") public void a() {}
                    @GetMapping(version="1.0") public void b() {}
                    public void configureApiVersioning(ApiVersionConfigurer config) {
                        config.setVersionParser(new RawParser());
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void regularLanguagesNeedAtLeastOneNonEmptyCommonSegment() {
        assertThat(RouteConstraint.overlaps("[0-9]{2}", "42|67")).isTrue();
        assertThat(RouteConstraint.overlaps("\\d{2,}", "[1-9][0-9]*")).isTrue();
        assertThat(RouteConstraint.overlaps("\\w+", "[A-Z_]{1,6}")).isTrue();
        assertThat(RouteConstraint.overlaps("a*b+c", "bbbc")).isTrue();
        assertThat(RouteConstraint.overlaps("[0-9]+", "[a-z]+")).isFalse();
        assertThat(RouteConstraint.overlaps("a*", "b?")).isFalse();
        assertThat(RouteConstraint.overlaps("a{5,7}", "a{1,4}")).isFalse();
        assertThat(RouteConstraint.overlaps("[ab]{999}", "[a-z]+")).isFalse();
        assertThat(RouteConstraint.overlaps("(a+)+b", "[ab]+")).isFalse();
        assertThat(clashes("@GetMapping(\"/{id:[0-9]+}\")", "@GetMapping(\"/{key:[0-9]{2}}\")")).hasSize(1);
        assertThat(clashes("@GetMapping(\"/{id:[0-9]+}\")", "@GetMapping(\"/{key:[a-z]+}\")")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"@PathVariable Optional<Long> id", "@PathVariable Map<String,String> all",
            "@PathVariable(required=false) Long id", "@PathVariable @Nullable String id",
            "@PathVariable(required=false) boolean id"})
    public void actualSpringArgumentsCanBeAbsent(String argument) {
        String source = handler("{\"/list\", \"/item/{id}\"}", argument);
        assertThat(RuleTests.lines(new PathVariableMismatchRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new OptionalPrimitiveParameterRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new OptionalAsFieldOrParameterRule(), source)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"@PathVariable(required=false) long id", "@PathVariable @Nullable int id"})
    public void nonBooleanPrimitivesAreReportedOnceOnlyIfAValueCanBeMissing(String argument) {
        String routes = handler("{\"/list\", \"/item/{id}\"}", argument);
        assertThat(RuleTests.lines(new PathVariableMismatchRule(), routes)).isEmpty();
        assertThat(RuleTests.lines(new OptionalPrimitiveParameterRule(), routes)).hasSize(1);
        assertThat(RuleTests.lines(new OptionalPrimitiveParameterRule(), handler("\"/{id}\"", argument))).isEmpty();
    }

    @Test
    public void chooseAnActualFailingRouteAcrossClassAndMethodAlternatives() {
        String source = handler("\"/{id}\"", "@PathVariable(\"id\") Map<String, String> all");
        PathVariableMismatchRule rule = new PathVariableMismatchRule();
        assertThat(RuleTests.check(rule, source.replace("\"/{id}\"", "{\"/list\", \"/{id}\"}")))
                .singleElement().extracting(Violation::message).asString().contains("/base/list");
        String argument = "@PathVariable String id";
        assertThat(RuleTests.check(rule, handler("{\"/{key}\", \"/{id}\"}", argument))).isEmpty();
        assertThat(RuleTests.check(rule, handler("{\"/{id}\", \"/{a}\"}", argument))).hasSize(1);
        assertThat(RuleTests.check(rule, handler("{\"/{id}\", \"/{key:[0-9]+}\"}", argument))).isEmpty();
        assertThat(RuleTests.check(rule, handler("EXTERNAL", argument))).isEmpty();
        assertThat(RuleTests.check(rule, handler("\"/{*id}\"", argument))).isEmpty();
        assertThat(RuleTests.check(rule, handler("\"/{id:[0-9]{2}}\"", argument))).isEmpty();
        assertThat(RuleTests.check(rule, handler("\"/items\"", "@company.PathVariable String id"))).isEmpty();
        assertThat(RuleTests.check(rule, handler("\"/items\"", "@PathVariable custom.Optional id"))).hasSize(1);
    }

    @Test
    public void useProjectConstantsIncludingConcatenatedSegments() {
        Map<String, String> files = Map.of("Urls.java", """
                class Urls {
                    static final String ONE = "/{key}";
                    static final String KEY = "id";
                }
                """, "Endpoint.java", handler("Urls.ONE + \"/detail\"", "@PathVariable(Urls.KEY) String id"));
        assertThat(RuleTests.checkProject(new PathVariableMismatchRule(), files))
                .singleElement().extracting(Violation::message).asString().contains("/base/{key}/detail");
    }

    @Test
    public void classLevelHttpMethodRestrictsRequestMappingsWithoutMethodMember() {
        RequestMappingWithoutMethodRule rule = new RequestMappingWithoutMethodRule();
        String source = """
                @RequestMapping(method={RequestMethod.GET,RequestMethod.POST})
                class Controller {
                    @RequestMapping("/users") public void list() {}
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("RequestMethod.GET,RequestMethod.POST", ""))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("@RequestMapping", "@custom.RequestMapping"))).isEmpty();
    }
}
