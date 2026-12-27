package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.ConflictingRouteAliasesRule;
import ru.akvine.zond.rules.logical.InvalidSpringRoutePatternRule;
import ru.akvine.zond.rules.logical.MultipleMethodMappingsRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class RouteDeclarationsPrecisionTest {
    private static final String HEAD = """
            @RestController @RequestMapping("/tenants/{tenant}")
            class Controller {
                private static final String PATH = "/orders";
                %s
                public String get(%s) { return "ok"; }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"/orders/{tenant}", "/{id}/{id}", "/orders/{item", "/orders/id}",
            "/orders/{item:}", "/{part.name}", "/{0name}", "/{*rest}/orders", "/a/**/orders",
            "/file-{*rest}", "/{id}/{*id}", "/{na{me}}"})
    public void rejectBrokenTemplatesIncludingClassPrefix(String path) {
        assertThat(RuleTests.lines(new InvalidSpringRoutePatternRule(),
                HEAD.formatted("@GetMapping(\"" + path + "\")", ""))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/orders/{id}", "/orders/{order-id}", "/orders/{id:[0-9]{2,4}}",
            "/{*rest}", "/a/**", "/a/*/orders", "/{name}.{ext}", "/{}", "/{_name}"})
    public void acceptMvcTemplatesParsedBySpring(String path) {
        assertThat(RuleTests.lines(new InvalidSpringRoutePatternRule(),
                HEAD.formatted("@GetMapping(\"" + path + "\")", ""))).isEmpty();
    }

    @Test
    public void preservePlaceholderAndExplicitAntMatcher() {
        InvalidSpringRoutePatternRule rule = new InvalidSpringRoutePatternRule();
        assertThat(RuleTests.lines(rule, HEAD.formatted("@GetMapping(\"/" + "$" + "{url}/**/items\")", "")))
                .isEmpty();
        assertThat(rule.checkContext(sample("@@application.properties\nspring.mvc.pathmatch.matching-strategy="
                + "ant_path_matcher\n@@Controller.java\n" + HEAD.formatted("@GetMapping(\"/a/**/b\")", ""))))
                .isEmpty();
    }

    @Test
    public void aliasArraysUseOrderAndDefaults() {
        ConflictingRouteAliasesRule rule = new ConflictingRouteAliasesRule();
        assertThat(RuleTests.lines(rule, HEAD.formatted("@PostMapping(value=PATH,path=\"/wrong\")", "")))
                .hasSize(1);
        assertThat(RuleTests.lines(rule,
                HEAD.formatted("@GetMapping(value={\"a\",\"b\"},path={\"b\",\"a\"})", ""))).hasSize(1);
        assertThat(RuleTests.lines(rule, HEAD.formatted("@PostMapping(value=PATH,path=\"/orders\")", "")))
                .isEmpty();
        assertThat(RuleTests.lines(rule, HEAD.formatted("@PostMapping(value={},path=\"/orders\")", "")))
                .isEmpty();
        assertThat(RuleTests.lines(rule, HEAD.formatted("@PostMapping(value=UNKNOWN,path=\"/orders\")", "")))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"RequestAttribute", "RequestParam", "RequestHeader", "CookieValue", "MatrixVariable",
            "SessionAttribute", "PathVariable"})
    public void nameAndValueMustReferToTheSameArgument(String annotation) {
        ConflictingRouteAliasesRule rule = new ConflictingRouteAliasesRule();
        String arg = "@" + annotation + "(value=\"id\",name=\"key\") String id";
        assertThat(RuleTests.lines(rule, HEAD.formatted("@GetMapping", arg))).hasSize(1);
        assertThat(RuleTests.lines(rule, HEAD.formatted("@GetMapping", arg.replace("key", "id")))).isEmpty();
        assertThat(RuleTests.lines(rule, HEAD.formatted("@GetMapping", arg.replace("@", "@custom.")))).isEmpty();
    }

    @Test
    public void repeatedAnnotationIsNotAMethodArray() {
        MultipleMethodMappingsRule rule = new MultipleMethodMappingsRule();
        assertThat(RuleTests.lines(rule, HEAD.formatted("@GetMapping @PostMapping", ""))).hasSize(1);
        assertThat(RuleTests.lines(rule,
                HEAD.formatted("@RequestMapping(method={RequestMethod.GET, RequestMethod.POST})", ""))).isEmpty();
        assertThat(RuleTests.lines(rule, HEAD.formatted("@GetMapping @custom.PostMapping", ""))).isEmpty();
    }
}
