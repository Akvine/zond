package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.RestClientContractMismatchRule;
import ru.akvine.zond.rules.security.RequestMappingWithoutMethodRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class FeignWirePrecisionTest {
    private static final String CLIENT = """
            @FeignClient(name = "${service}", contextId = "cart", path = "/api")
            interface Client {
                String ORDERS = "/orders";
                String LOCALE = "lang";
                @GetMapping(ORDERS) String lookup(%s);
            }
            @@application.properties
            service=orders
            spring.application.name=checkout
            """;

    private static final String SERVER = """
            @RestController
            @RequestMapping("/api")
            class Orders {
                private static final String ENDPOINT = "/orders";
                private static final String KEY = "lang";
                private static final boolean MANDATORY = false;
                @GetMapping(ENDPOINT)
                public String find(%s) { return ""; }
            }
            @@application.properties
            spring.application.name=orders
            """;

    @Test
    public void mergesHttpMethodsOnBothLevelsAndTreatsFeignRequestMappingAsGet() {
        String client = CLIENT.formatted("").replace("@GetMapping", "@RequestMapping");
        String server = SERVER.formatted("").replace("@GetMapping(ENDPOINT)",
                "@RequestMapping(path=ENDPOINT, method={RequestMethod.PUT,RequestMethod.POST})");
        assertThat(compare(client, server)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("POST", "PUT", "GET"));
        assertThat(compare(client, server.replace("RequestMethod.PUT", "RequestMethod.GET"))).isEmpty();
        assertThat(compare(client, server.replace("(\"/api\")", "(path=\"/api\",method=RequestMethod.GET)"))).isEmpty();
        assertThat(compare(client, SERVER.formatted("").replace("@GetMapping", "@RequestMapping"))).isEmpty();
        assertThat(new RequestMappingWithoutMethodRule().check(sample(client).sources().getFirst())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"@Nullable @RequestParam(KEY) String code", "@RequestParam(KEY) java.util.Optional<String> code",
            "@RequestParam(value=KEY, required=MANDATORY) String code", "@RequestParam(value=KEY, defaultValue=\"en\") String code",
            "@RequestHeader java.util.Map<String, String> headers", "@RequestBody java.util.Optional<String> order"})
    public void optionalArgumentsAreNotPartOfTheMinimumContract(String argument) {
        assertThat(compare(CLIENT.formatted(""), SERVER.formatted(argument))).isEmpty();
    }

    @Test
    public void comparesParametersByResolvedWireNameAndLocation() {
        String server = SERVER.formatted("@RequestParam(KEY) String code");
        String client = CLIENT.formatted("@RequestParam(LOCALE) String locale");
        assertThat(compare(client, server)).isEmpty();
        assertThat(compare(client.replace("lang", "Lang"), server)).hasSize(1);
        assertThat(compare(client.replace("@RequestParam", "@RequestHeader"), server)).hasSize(1);
        assertThat(compare(CLIENT.formatted("@RequestParam Map<String, String> fields"), server)).isEmpty();
        assertThat(compare(CLIENT.formatted("@RequestHeader Map<String, String> fields"), server)).hasSize(1);
        assertThat(compare(CLIENT.formatted(""), server.replace("String code", "Map<String, String> codes"))).hasSize(1);
    }

    @Test
    public void honorsDefaultsWithClientContextIdIncludingListSyntax() {
        String server = SERVER.formatted("@RequestParam(KEY) String code, @RequestHeader(\"X-Id\") String user");
        String prefix = "spring.cloud.openfeign.client.config.";
        String client = CLIENT.formatted("") + prefix + "cart.defaultQueryParameters.lang[0]=de\n"
                + prefix + "default.defaultRequestHeaders.x-id[0]=test\n";
        assertThat(compare(client, server)).isEmpty();
        assertThat(compare(client.replace("cart.defaultQuery", "orders.defaultQuery"), server)).hasSize(1);
        assertThat(compare(client.replace("x-id", "id"), server)).hasSize(1);
        assertThat(compare(CLIENT.formatted("") + prefix + "cart.url=http://external.invalid\n", server)).isEmpty();
    }

    @Test
    public void mappingAndLiteralQueryPartsContributeValues() {
        String server = SERVER.formatted("").replace("@GetMapping(ENDPOINT)",
                "@GetMapping(path=ENDPOINT, params=\"lang=de\")");
        String mapped = CLIENT.formatted("").replace("(ORDERS)", "(value=ORDERS, params=\"lang=de\")");
        assertThat(compare(mapped, server)).isEmpty();
        assertThat(compare(mapped.replace("lang=de", "lang=es"), server)).hasSize(1);
        assertThat(compare(mapped, server.replace("lang=de", "lang!=de"))).hasSize(1);
        assertThat(compare(mapped, server.replace("lang=de", "!lang"))).hasSize(1);
        assertThat(compare(CLIENT.formatted("").replace("/orders", "/orders?lang=de"), server)).isEmpty();
        assertThat(compare(CLIENT.formatted("").replace("/orders", "/orders?other=de"), server)).hasSize(1);
    }

    @Test
    public void classConditionsUseCaseInsensitiveHeadersAndCaseSensitiveValues() {
        String server = SERVER.formatted("").replace("(\"/api\")", "(path=\"/api\", headers=\"X-Op=SUBMIT\")");
        String client = CLIENT.formatted("").replace("(ORDERS)", "(value=ORDERS, headers=\"x-op=SUBMIT\")");
        assertThat(compare(client, server)).isEmpty();
        assertThat(compare(CLIENT.formatted(""), server)).hasSize(1);
        assertThat(compare(client.replace("SUBMIT", "submit"), server)).hasSize(1);
        assertThat(compare(CLIENT.formatted("@RequestHeader(\"X-Op\") String op"), server)).isEmpty();
    }

    @Test
    public void pathAndHeaderDoNotProvideRequestBody() {
        String server = SERVER.formatted("@PathVariable String id, @RequestBody String data")
                .replace("/orders", "/orders/{id}");
        String client = CLIENT.formatted("@PathVariable String order, @RequestHeader(\"x\") String op")
                .replace("/orders", "/orders/{order}");
        assertThat(compare(client, server)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("тело"));
        assertThat(compare(client, server.replace("@RequestBody", "@Nullable @RequestBody"))).isEmpty();
        assertThat(compare(client.replace("@RequestHeader(\"x\")", "@RequestBody"), server)).isEmpty();
    }

    @Test
    public void skipsUnknownProfilesCustomContractsAndUnrelatedAnnotations() {
        String server = SERVER.formatted("@RequestParam(KEY) String code");
        String client = CLIENT.formatted("");
        assertThat(compare(client.replace("orders\nspring", "pricing\nspring"), server)).isEmpty();
        assertThat(compare(client.replace("@FeignClient(", "@FeignClient(configuration=Special.class,"), server)).isEmpty();
        assertThat(compare("import local.FeignClient;\n" + client, server)).isEmpty();
        assertThat(compare(client.replace("service=orders", "service=${external.service}"), server)).isEmpty();
    }

    private List<Violation> compare(String client, String server) {
        return new RestClientContractMismatchRule().checkParts(List.of(sample(client), sample(server)));
    }
}
