package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.logical.InvalidMappingPathRule;
import ru.akvine.zond.rules.logical.RestClientContractMismatchRule;
import ru.akvine.zond.rules.logical.UnknownFieldInQueryRule;
import ru.akvine.zond.rules.support.ApplicationEntrypoints;
import ru.akvine.zond.rules.support.LombokAccessors;
import ru.akvine.zond.rules.support.PrivateMemberUses;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;
import static ru.akvine.zond.rules.EnterpriseSamples.verify;

public class EnterpriseContractPrecisionTest {
    private static final String CLIENT = """
            @FeignClient(name="${order.service}", path="/api")
            interface Client {
                @PostMapping("/order/{id}") void create(@RequestHeader("X-User") String user,
                    @PathVariable String id, @RequestBody Payload data);
            }
            record Payload(String title) {}
            @@application.properties
            spring.application.name=checkout
            order.service=orders
            """;
    private static final String SERVER = """
            @RestController class Server {
                @PostMapping("/order/{orderId}") void create(@RequestHeader("x-user") String user,
                    @PathVariable String orderId, @Valid @RequestBody Form data) {}
            }
            record Form(@NotBlank String name) {}
            @@application.properties
            spring.application.name=orders
            server.servlet.context-path=/api
            """;
    private static final String CRITERIA = """
            import jakarta.persistence.criteria.Root;
            @Entity class Invoice { Customer customer; }
            @Entity class Customer { String code; }
            class Dao {
                void lookup(Root<Invoice> invoices) {
                    invoices.join(Invoice_.customer).get("absent");
                }
            }
            """;

    public List<String> compare(String client, String server) {
        RestClientContractMismatchRule rule = new RestClientContractMismatchRule();
        return rule.checkParts(List.of(sample(client), sample(server))).stream().map(issue -> issue.message()).toList();
    }

    @Test
    public void findsRequiredJsonFieldAcrossApplications() {
        assertThat(compare(CLIENT, SERVER)).singleElement().asString().contains("JSON 'name'");
        assertThat(compare(CLIENT, SERVER.replace("@NotBlank ", ""))).isEmpty();
    }

    @Test
    public void accountsForWireNamesAndAliases() {
        assertThat(compare(CLIENT.replace("String title", "@JsonProperty(\"name\") String title"), SERVER)).isEmpty();
        assertThat(compare(CLIENT, SERVER.replace("@NotBlank", "@NotBlank @JsonAlias(\"title\")"))).isEmpty();
        assertThat(compare(CLIENT, SERVER.replace("@Valid ", ""))).isEmpty();
        assertThat(compare(CLIENT, SERVER.replace("@NotBlank", "@JsonProperty(required=true)"))).hasSize(1);
    }

    @Test
    public void noInferenceWithExternalServiceOrCustomSerializer() {
        assertThat(compare(CLIENT.replace("service=orders", "service=warehouse"), SERVER)).isEmpty();
        assertThat(compare(CLIENT.replace("record Payload", "@JsonSerialize record Payload"), SERVER)).isEmpty();
        assertThat(compare(CLIENT, SERVER + "spring.jackson.property-naming-strategy=SNAKE_CASE")).isEmpty();
    }

    @Test
    public void repeatedServiceNamesAreAmbiguous() {
        List<ScanContext> parts = List.of(sample(CLIENT), sample(SERVER), sample(SERVER.replace("Server", "Server2")));
        assertThat(new RestClientContractMismatchRule().checkParts(parts)).isEmpty();
    }

    @Test
    public void checksRequestHeadersCaseInsensitively() {
        String server = SERVER.replace("@NotBlank ", "");
        assertThat(compare(CLIENT, server)).isEmpty();
        assertThat(compare(CLIENT.replace("X-User", "X-Other"), server)).singleElement().asString().contains("x-user");
        assertThat(compare(CLIENT, server.replace("(\"x-user\")", "(value=\"tenant\",required=false)"))).isEmpty();
    }

    @Test
    public void missingRequiredBody() {
        String client = "@FeignClient(\"demo\") interface Api { @PostMapping(\"/run\") void send(); }";
        String server = "@RestController class Server { @PostMapping(\"/run\") void run(@RequestBody Job job) {} }";
        verify(new RestClientContractMismatchRule(), client + server,
                client + server.replace("@RequestBody", "@RequestBody(required=false)"));
    }

    @Test
    public void handlesOverloadedRoutesByVerb() {
        String server = SERVER.replace("@RestController class Server {", """
                @RestController class Server {
                    @GetMapping("/order/{id}") String find() { return ""; }
                """);
        assertThat(compare(CLIENT, server)).hasSize(1);
        assertThat(compare(CLIENT, server.replace("@NotBlank ", ""))).isEmpty();
    }

    @Test
    public void criteriaMetamodelNavigatesToRelatedEntity() {
        UnknownFieldInQueryRule rule = new UnknownFieldInQueryRule();
        assertThat(rule.checkProject(RuleTests.project(Map.of("Dao.java", CRITERIA))))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("Customer.absent"));
        assertThat(rule.checkProject(RuleTests.project(Map.of("Dao.java", CRITERIA.replace("absent", "code"))))).isEmpty();
    }

    @Test
    public void criteriaResolvesMixedPathFromRootToLeafAcrossLocalVariables() {
        String source = """
                import jakarta.persistence.criteria.*;
                @Entity class Invoice { Customer customer; }
                @Entity class Customer { Address address; }
                @Entity class Address { Country country; }
                @Entity class Country { String code; }
                class Dao {
                    public void lookup(Root<Invoice> invoices) {
                        Path<Address> address = invoices.join(Invoice_.customer).get("address");
                        address.get(Address_.country).get("missing");
                    }
                }
                """;
        UnknownFieldInQueryRule rule = new UnknownFieldInQueryRule();
        assertThat(rule.checkProject(RuleTests.project(Map.of("Dao.java", source))))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("Country.missing"));
        assertThat(rule.checkProject(RuleTests.project(Map.of("Dao.java", source.replace("missing", "code"))))).isEmpty();
    }

    @Test
    public void specificationUsesActualRelationshipDespiteReversedJoinGenerics() {
        String source = """
                import javax.persistence.criteria.*;
                import org.springframework.data.jpa.domain.Specification;
                @Entity class Operation { Code qrCode; }
                @Entity class Code { Team team; }
                @Entity class Team { String title; }
                class Criteria {
                    public Specification<Operation> byTeam() {
                        return (root, query, cb) -> {
                            Join<Code, Operation> qr = root.join("qrCode");
                            Join<Team, Code> team = qr.join("team");
                            return cb.isNotNull(team.get("title"));
                        };
                    }
                }
                """;
        UnknownFieldInQueryRule rule = new UnknownFieldInQueryRule();
        assertThat(rule.checkProject(RuleTests.project(Map.of("Criteria.java", source)))).isEmpty();
        assertThat(rule.checkProject(RuleTests.project(Map.of("Criteria.java", source.replace("get(\"title\")", "get(\"name\")")))))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("Team.name"));
    }

    @Test
    public void staleGeneratedAttributeAndForeignRoot() {
        UnknownFieldInQueryRule rule = new UnknownFieldInQueryRule();
        String stale = CRITERIA.replace("Invoice_.customer", "Invoice_.missing");
        assertThat(rule.checkProject(RuleTests.project(Map.of("Dao.java", stale)))).hasSize(1);
        assertThat(rule.checkProject(RuleTests.project(Map.of("Dao.java", stale.replace("jakarta.persistence", "vendor"))))).isEmpty();
    }

    @Test
    public void mapsInheritedPropertiesOfRecordsAndBeans() {
        String code = """
                record Address(String code) {}
                @Data class Base { Address location; }
                @Data class Order extends Base {}
                record Dto(String region) {}
                @Mapper interface OrderMapper {
                    @Mapping(target="region", source="location.wrong") Dto map(Order order);
                }
                """;
        verify(new InvalidMappingPathRule(), code, code.replace("wrong", "code"));
        String valid = code.replace("wrong", "code");
        verify(new InvalidMappingPathRule(), valid.replace("target=\"region\"", "target=\"state\""), valid);
    }

    @Test
    public void unknownParentDoesNotProveAbsentField() {
        String code = """
                class Order extends LibraryEntity {}
                record Dto(String code) {}
                @Mapper interface M { @Mapping(target="code", source="external") Dto map(Order o); }
                """;
        assertThat(new InvalidMappingPathRule().checkContext(sample(code))).isEmpty();
    }

    @Test
    public void nestedLombokAccessorsKeepParentPrefixAndAllowOverride() {
        SourceFile source = RuleTests.parse(Path.of("Outer.java"), """
                @Accessors(prefix="m",fluent=true) class Outer {
                    @Data class Inner {
                        String mTitle;
                        @Accessors(fluent=false) int mCount;
                        @Getter(AccessLevel.NONE) int mHidden;
                    }
                }
                """);
        ClassOrInterfaceDeclaration inner = source.unit().findAll(ClassOrInterfaceDeclaration.class).getLast();
        LombokAccessors accessors = LombokAccessors.of(inner);
        assertThat(accessors.getter("title")).isPresent();
        assertThat(accessors.getter("getCount")).isPresent();
        assertThat(accessors.getter("hidden")).isEmpty();
    }

    @Test
    public void javaModuleProviderHasPreciseSignature() {
        List<SourceFile> sources = RuleTests.project(Map.of(
                "module-info.java", "module shop { provides api.Task with shop.Factory; }",
                "Factory.java", """
                package shop;
                public class Factory {
                    public static Task provider() { return null; }
                    public static Task provider(String unused) { return null; }
                }
                """));
        ApplicationEntrypoints.install(sources);
        List<MethodDeclaration> methods = sources.stream()
                .flatMap(file -> file.nodesOf(MethodDeclaration.class).stream()).toList();
        assertThat(methods).extracting(ApplicationEntrypoints::registered).containsExactly(true, false);
    }

    @Test
    public void beanLifecycleIsRecognizedAcrossFiles() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "Factory.java", "class Factory { @Bean(initMethod=\"warm\") Cache cache() { return new Cache(); } }",
                "Cache.java", "class Cache { private void warm() {} private void warm(int x) {} }"));
        ApplicationEntrypoints.install(files);
        List<MethodDeclaration> methods = files.stream().flatMap(file -> file.nodesOf(MethodDeclaration.class).stream())
                .filter(method -> method.getNameAsString().equals("warm")).toList();
        assertThat(methods).extracting(PrivateMemberUses::candidate).containsExactly(false, true);
    }

    @Test
    public void reflectionMetadataKeepsOnlyRegisteredOverload(@TempDir Path directory) throws IOException {
        Path config = directory.resolve("src/main/resources/META-INF/native-image/demo");
        Files.createDirectories(config);
        Files.writeString(config.resolve("reachability-metadata.json"), """
                {"reflection":[{"type":"shop.Task","methods":[{"name":"run","parameterTypes":["java.lang.String"]}]}]}
                """);
        SourceFile file = RuleTests.parse(directory.resolve("src/main/java/shop/Task.java"), """
                package shop; class Task { private void run() {} private void run(String job) {} }
                """);
        ApplicationEntrypoints.install(List.of(file));
        assertThat(file.nodesOf(MethodDeclaration.class)).extracting(PrivateMemberUses::candidate).containsExactly(true, false);
    }

    @Test
    public void onlyActiveValidationGroupsRequirePayloadMembers() {
        String grouped = SERVER.replace("@NotBlank", "@NotBlank(groups=Create.class)");
        assertThat(compare(CLIENT, grouped)).isEmpty();
        assertThat(compare(CLIENT, grouped.replace("@Valid", "@Validated(Update.class)"))).isEmpty();
        assertThat(compare(CLIENT, grouped.replace("@Valid", "@Validated(Create.class)"))).hasSize(1);
    }

    @Test
    public void defaultHeaderFromFeignConfigurationSatisfiesContract() {
        String server = SERVER.replace("@NotBlank ", "").replace("x-user", "tenant");
        String property = "spring.cloud.openfeign.client.config.orders.defaultRequestHeaders.Tenant[0]=example";
        assertThat(compare(CLIENT + property, server)).isEmpty();
        assertThat(compare(CLIENT + property.replace("orders.", "billing."), server)).hasSize(1);
    }
}
