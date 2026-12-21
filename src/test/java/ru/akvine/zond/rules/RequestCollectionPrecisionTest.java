package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.UnboundedRequestCollectionRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class RequestCollectionPrecisionTest {
    private final UnboundedRequestCollectionRule rule = new UnboundedRequestCollectionRule();

    @Test
    public void onlyFiniteMaximaOnCollectionOrGetterBoundElementCount() {
        String source = """
                class ImportRequest {
                    @Size(min = 1) List<String> names;
                    @Size(max = 100) Set<Long> keys;
                    @Size(max = Integer.MAX_VALUE) List<Long> identifiers;
                    @Size List<String> descriptions;
                    List<@Size(max = 3) String> initials;
                    List<String> data;
                    @Size(max = 10) public List<String> getData() { return data; }
                    @Size(max = 2_147_483_647) List<String> labels;
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2, 4, 5, 6, 9);
    }

    @Test
    public void requireConstructionAndSerializationAndKeepMixedUses() {
        String code = """
                class SendRequest { private List<Long> data; }
                class Client {
                    public void send() {
                        SendRequest outgoing = new SendRequest();
                        post(encode(outgoing));
                    }
                    private byte[] encode(SendRequest request) {
                        return mapper.writeValueAsBytes(request);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("private byte[]", "public byte[]"))).containsExactly(1);
        assertThat(RuleTests.lines(rule, code.replace("writeValueAsBytes", "encodeUnknown"))).containsExactly(1);
        assertThat(RuleTests.lines(rule, code + "class Reader { Object read() { return parse(SendRequest.class); } }"))
                .containsExactly(1);
        assertThat(RuleTests.lines(rule, code + "@RestController class Api { public void accept(@RequestBody SendRequest r) {} }"))
                .containsExactly(1);
    }

    @Test
    public void followValidatedArgumentThroughLocalAliasEvenWhenSomePathsBypassValidation() {
        String source = """
                class Change { Set<String> names; Set<String> tags; Set<String> errors; }
                @RestController class Api {
                    private Validator validator;
                    public void send(@RequestBody Change body) {
                        if (isEnabled()) { validator.verify(body); }
                    }
                }
                class Validator {
                    private CustomPropertyService settings;
                    public void verify(Change request) {
                        Set<String> values = request.getNames();
                        verifySize(request.getTags(), values);
                        if (request.getErrors().size() < 1) { throw new ValidationException(); }
                    }
                    private void verifySize(Set<String> other, Set<String> items) {
                        if (items.size() > settings.getItemCount(bankId)) { throw new ValidationException(); }
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, source);
        assertThat(findings).extracting(Violation::confidence)
                .containsExactly(Confidence.SUSPICION, Confidence.PROBABLE, Confidence.PROBABLE);
        assertThat(findings.getFirst().message()).contains("проверка размера", "всех путях");
        assertThat(RuleTests.check(rule, source.replace("throw new ValidationException()", "log()")))
                .extracting(Violation::confidence).containsOnly(Confidence.PROBABLE);
        assertThat(RuleTests.check(rule, source.replace("settings.getItemCount(bankId)", "request.getLimit()")))
                .extracting(Violation::confidence).containsOnly(Confidence.PROBABLE);
    }

    @Test
    public void ignoreDisconnectedValidatorAndReassignedInputs() {
        String source = """
                class Batch { List<Long> ids; }
                @RestController class Api {
                    @Value("limit") private int maximum;
                    public void send(@RequestBody Batch request) {
                        check(request);
                    }
                    private void check(Batch batch) {
                        if (batch != null && maximum < batch.getIds().size()) { throw new BadRequest(); }
                    }
                }
                """;
        assertThat(RuleTests.check(rule, source)).extracting(Violation::confidence).containsExactly(Confidence.SUSPICION);
        assertThat(RuleTests.check(rule, source.replace("check(request);", "sendElsewhere(request);")))
                .extracting(Violation::confidence).containsExactly(Confidence.PROBABLE);
        assertThat(RuleTests.check(rule, source.replace("if (batch", "batch = other(); if (batch")))
                .extracting(Violation::confidence).containsExactly(Confidence.PROBABLE);
    }
}
