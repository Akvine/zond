package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledRequestValueParseRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RequestParsingPrecisionTest {
    private static final String API = """
            package shop.order;
            @RestController @PublicApi class Orders extends WebBase {
                @GetMapping("/orders")
                Object read(@RequestParam String id) {
                    return UUID.fromString(id);
                }
            }
            class WebBase {}
            @interface PublicApi {}
            """;
    private static final String HANDLER = """
            @ExceptionHandler(IllegalArgumentException.class)
            ResponseEntity<?> invalid() { return ResponseEntity.badRequest().build(); }
            """;
    private static final String INPUT = """
            @RestController class Endpoint {
                @GetMapping("/states")
                Object read(@RequestParam String raw, @RequestParam String other, @RequestParam boolean enabled) {
                    %s
                    return Status.valueOf(raw);
                }
            }
            enum Status { READY }
            enum Role { READY, OTHER }
            """;

    @Test
    public void scopedAdviceMatchesAnyOfItsDeclaredSelectors() {
        for (String selector : List.of("assignableTypes = Orders.class", "assignableTypes = WebBase.class",
                "annotations = PublicApi.class", "basePackages = \"shop\"", "value = {\"sales\", \"shop.order\"}",
                "basePackageClasses = WebBase.class", "basePackages = \"test\", assignableTypes = Orders.class")) {
            assertThat(withAdvice(selector)).as(selector).isEmpty();
        }
    }

    @Test
    public void otherControllersAndPackagesDoNotMaskErrors() {
        for (String selector : List.of("assignableTypes = Billing.class", "annotations = AdminOnly.class",
                "basePackages = \"shop.ord\"", "\"shop.order.api\"", "basePackageClasses = Billing.class")) {
            assertThat(withAdvice(selector)).as(selector).hasSize(1);
        }
        assertThat(scan(API + " @RestController class Other { " + HANDLER + " }")).hasSize(1);
        assertThat(scan(API + " class Helper { " + HANDLER + " }")).hasSize(1);
        assertThat(scan(API.replace("extends WebBase {", "extends WebBase { " + HANDLER))).isEmpty();
    }

    @Test
    public void exceptionMapperOnlyCoversJaxRsRequests() {
        assertThat(scan(API + """
                @Provider class Mapper implements ExceptionMapper<IllegalArgumentException> {
                    public Response toResponse(IllegalArgumentException ex) { return Response.status(400).build(); }
                }
                """)).hasSize(1);
    }

    @Test
    public void enumChecksMustRejectTheSameValueForTheSameEnum() {
        for (String guard : List.of("Status.values();", "Objects.requireNonNull(raw);",
                "if (enabled) { validate(raw); }", "if (enabled) { return UUID.fromString(\"constant\"); }",
                "if (EnumUtils.isValidEnum(Status.class, raw)) { return null; }",
                "if (!EnumUtils.isValidEnum(Role.class, raw)) { return null; }",
                "if (!EnumUtils.isValidEnum(Status.class, other)) { return null; }",
                "if (!EnumUtils.isValidEnum(Status.class, raw)) { return null; } raw = other;",
                "if (Arrays.stream(Status.values()).noneMatch(it -> it.name().equals(other))) { return null; }")) {
            assertThat(scan(INPUT.formatted(guard))).as(guard).hasSize(1);
        }
        for (String guard : List.of("if (!EnumUtils.isValidEnum(Status.class, raw)) { return null; }",
                "if (EnumUtils.getEnum(Status.class, raw) == null) { return null; }",
                "if (Arrays.stream(Status.values()).noneMatch(it -> it.name().equals(raw))) { return null; }")) {
            assertThat(scan(INPUT.formatted(guard))).as(guard).isEmpty();
        }
    }

    @Test
    public void validationAfterTheParseIsTooLate() {
        String body = INPUT.formatted("Status state = Status.valueOf(raw); Status.values();")
                .replace("return Status.valueOf(raw);", "return state;");
        assertThat(scan(body)).hasSize(1);
    }

    @Test
    public void onlyTheRelevantCallerArgumentProtectsTheConversion() {
        String api = """
                @RestController class Endpoint {
                    @GetMapping("/order")
                    Object read(@RequestParam String user, @RequestParam String order) {
                        verify(user);
                        return convert(user, order);
                    }
                    private Object convert(String name, String id) {
                        return UUID.fromString(id);
                    }
                }
                """;
        assertThat(scan(api)).hasSize(1);
        assertThat(scan(api.replace("verify(user)", "verify(order)"))).isEmpty();
        assertThat(scan(api.replace("return convert(user, order);", """
                try { return convert(user, order); } catch (IllegalArgumentException ex) { return null; }
                """))).isEmpty();
    }

    private List<Violation> scan(String code) {
        return RuleTests.check(new UnhandledRequestValueParseRule(), code);
    }

    private List<Violation> withAdvice(String selector) {
        String advice = """
                package shop.billing;
                import shop.order.Orders;
                import shop.order.WebBase;
                import shop.order.PublicApi;
                class Billing {}
                @interface AdminOnly {}
                @RestControllerAdvice(%s)
                class Advice { %s }
                """.formatted(selector, HANDLER);
        return RuleTests.checkProject(new UnhandledRequestValueParseRule(),
                Map.of("shop/order/Orders.java", API, "shop/billing/Advice.java", advice));
    }

    @Test
    public void rethrownParseErrorIsStillUnresolved() {
        String template = INPUT.replace("return Status.valueOf(raw);", """
                try { return Status.valueOf(raw); }
                catch (IllegalArgumentException ex) { %s }
                """).formatted("", "%s");
        assertThat(scan(template.formatted("throw ex;"))).hasSize(1);
        assertThat(scan(template.formatted("throw new IllegalStateException(ex);"))).hasSize(1);
        assertThat(scan(template.formatted("throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex);"))).isEmpty();
    }

    @Test
    public void ignoredBooleanValidationAndReassignedAliasDoNotProveAnything() {
        String source = INPUT.replace("@GetMapping", """
                boolean checkStatus(String raw) { return "READY".equals(raw); }
                void verifyStatus(String raw) { if (!checkStatus(raw)) { throw new BadRequest(); } }
                @GetMapping""");
        assertThat(scan(source.formatted("checkStatus(raw);"))).hasSize(1);
        assertThat(scan(source.formatted("if (!checkStatus(raw)) { return null; }"))).isEmpty();
        assertThat(scan(source.formatted("verifyStatus(raw); raw = other;"))).hasSize(1);
    }

    @Test
    public void validationFollowsTheMatchingPropertyViaAMapper() {
        String source = """
                @RestController class Endpoint {
                    @PostMapping("/order") Object create(@RequestBody Form request) {
                        verify(request.getStatus());
                        Order order = convert(request);
                        return save(order);
                    }
                    private Order convert(Form form) {
                        return new Order().setStatus(form.getStatus());
                    }
                    private Object save(Order command) { return Status.valueOf(command.getStatus()); }
                }
                class Form { String status; String id; }
                class Order { String status; }
                enum Status { READY }
                """;
        assertThat(scan(source)).isEmpty();
        assertThat(scan(source.replace("verify(request.getStatus())", "verify(request.getId())"))).hasSize(1);
        assertThat(scan(source.replace("verify(request.getStatus());", ""))).hasSize(1);
    }

    @Test
    public void streamElementCanBeCheckedAlongWithTheRequest() {
        String source = """
                @RestController class Endpoint {
                    @PostMapping("/orders") Object read(@RequestBody Form input) {
                        validator.verify(input);
                        return convert(input);
                    }
                    private Object convert(Form dto) {
                        return dto.getStates().stream().map(s -> Status.valueOf(s.toUpperCase())).toList();
                    }
                }
                class Form { List<String> states; }
                enum Status { READY }
                """;
        assertThat(scan(source)).isEmpty();
        assertThat(scan(source.replace("validator.verify(input);", ""))).hasSize(1);
    }

    @Test
    public void messageHandlingDoesNotSuggestHttpStatus() {
        String source = """
                class Consumer {
                    @RabbitListener(queues = "events")
                    void process(String id) { UUID.fromString(id); }
                }
                """;
        assertThat(scan(source)).singleElement().satisfies(item -> assertThat(item.message())
                .contains("сообщение из очереди").doesNotContain("400", "500"));
    }

    @Test
    public void aSharedPropertyNameDoesNotProveObjectIdentity() {
        String source = """
                @RestController class Writer {
                    @GetMapping("/set")
                    void set(@RequestParam String raw, Config config) { config.setId(raw); }
                }
                class Reader {
                    Object read(Config config) { return UUID.fromString(config.getId()); }
                }
                class Config { String id; }
                """;
        assertThat(scan(source)).singleElement().satisfies(item -> {
            assertThat(item.confidence()).isEqualTo(ru.akvine.zond.enums.Confidence.SUSPICION);
            assertThat(item.message()).contains("типу и имени поля");
        });
    }
}
