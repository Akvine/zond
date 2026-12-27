package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.FeignMissingOperationRule;
import ru.akvine.zond.rules.logical.FeignMultipleBodiesRule;
import ru.akvine.zond.rules.logical.FeignMultipleMapsRule;
import ru.akvine.zond.rules.logical.FeignMultiplePathsRule;
import ru.akvine.zond.rules.logical.FeignMultipleVerbsRule;
import ru.akvine.zond.rules.logical.FeignTypeMappingRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class FeignSetupPrecisionTest {
    private static final String CLIENT = """
            @FeignClient("orders")
            interface Client {
                String A = "/a";
                String B = "/b";
                %s
            }
            """;

    @Test
    public void checksAlternativeMethodsAndPathsBeforeDeduplication() {
        String address = CLIENT.formatted("@GetMapping(path={A, B}) String get();");
        FeignMultiplePathsRule paths = new FeignMultiplePathsRule();
        assertThat(paths.checkContext(sample(address))).hasSize(1);
        assertThat(paths.checkContext(sample(address.replace("{A, B}", "{A}")))).isEmpty();
        String verbs = CLIENT.formatted("@RequestMapping(method={GET, GET}) String get();");
        FeignMultipleVerbsRule methods = new FeignMultipleVerbsRule();
        assertThat(methods.checkContext(sample(verbs))).hasSize(1);
        assertThat(methods.checkContext(sample(verbs.replace("{GET, GET}", "{}")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"RequestHeader", "RequestParam"})
    public void namedMapsRemainMapsButApplicationTypesDoNot(String annotation) {
        String pair = CLIENT.formatted("@GetMapping void read(@%s Map a, @%s(\"b\") Map b);"
                .formatted(annotation, annotation));
        FeignMultipleMapsRule maps = new FeignMultipleMapsRule();
        assertThat(maps.checkContext(sample(pair))).hasSize(1);
        assertThat(maps.checkContext(sample("import shop.Map;\n" + pair))).isEmpty();
        assertThat(maps.checkContext(sample(pair.replace("Map b", "String b")))).isEmpty();
        assertThat(maps.checkContext(sample(pair.replace("Map a", "List<String> a")))).isEmpty();
    }

    @Test
    public void implicitBodyExcludesTransportArguments() {
        String method = CLIENT.formatted("@PostMapping void save(@Valid @RequestBody Job data, String source);");
        FeignMultipleBodiesRule rule = new FeignMultipleBodiesRule();
        assertThat(rule.checkContext(sample(method))).hasSize(1);
        assertThat(rule.checkContext(sample(method.replace("String source", "java.net.URI source")))).isEmpty();
        assertThat(rule.checkContext(sample(method.replace("String source", "@RequestParam String source")))).isEmpty();
    }

    @Test
    public void respectsAlternativeContractsAndOrdinaryInterfaceMethods() {
        String mapped = CLIENT.formatted("@PostMapping void save();").replace("interface Client",
                "@RequestMapping(headers=\"X-Version=2\") interface Client");
        FeignTypeMappingRule rule = new FeignTypeMappingRule();
        assertThat(rule.checkContext(sample(mapped))).hasSize(1);
        assertThat(rule.checkContext(sample("import example.FeignClient;\n" + mapped))).isEmpty();
        assertThat(rule.checkContext(sample(mapped + "@@application.properties\n"
                + "spring.cloud.openfeign.client.config.orders.contract=example.Contract\n"))).isEmpty();
        FeignMissingOperationRule missing = new FeignMissingOperationRule();
        String plain = CLIENT.formatted("static void a() {} default void b() {} @Deprecated void old();");
        assertThat(missing.checkContext(sample(plain))).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("old"));
        assertThat(missing.checkContext(sample(plain.replace("interface Client", "interface Client extends Base")))).isEmpty();
        assertThat(missing.checkContext(sample(CLIENT.formatted("@RemoteCall void save();")))).isEmpty();
    }
}
