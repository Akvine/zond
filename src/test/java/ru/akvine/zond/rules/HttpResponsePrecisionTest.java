package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.ClientInputAsServerFailureRule;
import ru.akvine.zond.rules.logical.ConflictingResponseStatusRule;
import ru.akvine.zond.rules.logical.CreatedResourceWithoutLocationRule;
import ru.akvine.zond.rules.logical.ForbiddenResponseBodyRule;
import ru.akvine.zond.rules.logical.ForbiddenResponseLengthRule;
import ru.akvine.zond.rules.logical.IgnoredResponseWithReasonRule;
import ru.akvine.zond.rules.logical.IncorrectContentLengthRule;
import ru.akvine.zond.rules.logical.InvalidHttpStatusRule;
import ru.akvine.zond.rules.logical.InvalidRetryAfterRule;
import ru.akvine.zond.rules.logical.MethodNotAllowedWithoutAllowRule;
import ru.akvine.zond.rules.logical.ProblemDetailStatusMismatchRule;
import ru.akvine.zond.rules.logical.SuccessfulExceptionResponseRule;
import ru.akvine.zond.rules.logical.UnauthorizedWithoutChallengeRule;
import ru.akvine.zond.rules.logical.WrongProtocolErrorStatusRule;
import ru.akvine.zond.rules.support.web.HttpHeaderValues;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

public class HttpResponsePrecisionTest {
    private static String sample(String route, String body) {
        return source(route, "ResponseEntity<?>", body, "");
    }

    private static String source(String route, String type, String body, String helpers) {
        return """
                import java.net.URI;
                import java.nio.charset.StandardCharsets;
                import org.springframework.http.*;
                import org.springframework.web.*;
                import org.springframework.web.bind.annotation.*;
                import static org.springframework.http.HttpStatus.*;
                @RestControllerAdvice
                @RestController
                public final class Routes {
                    %s
                    public %s serve(boolean present) {
                        %s
                    }
                    %s
                }
                """.formatted(route, type, body, helpers);
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 103, 204, 205, 304})
    public void suppressesOnlyEmptyResponsesForCodesThatForbidContent(int code) {
        ForbiddenResponseBodyRule rule = new ForbiddenResponseBodyRule();
        String source = sample("@GetMapping", "return ResponseEntity.status(" + code + ").body(\"data\");");
        assertThat(RuleTests.lines(rule, source)).containsExactly(12);
        assertThat(RuleTests.lines(rule, source.replace("body(\"data\")", "build()"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("\"data\"", "null"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("\"data\"", "new byte[0]"))).isEmpty();
    }

    @Test
    public void relatesStatusAndPayloadToTheSameBranch() {
        String body = "HttpStatus code = present ? OK : NO_CONTENT; "
                + "String data = present ? \"data\" : null; return ResponseEntity.status(code).body(data);";
        ForbiddenResponseBodyRule rule = new ForbiddenResponseBodyRule();
        assertThat(RuleTests.lines(rule, sample("@GetMapping", body))).isEmpty();
        assertThat(RuleTests.lines(rule, sample("@GetMapping", body.replace("data = present", "data = !present"))))
                .hasSize(1);
        String changed = "ResponseEntity<?> out; if (present) { out = ResponseEntity.status(204).body(1); }"
                + " else { out = ResponseEntity.ok(1); } return out;";
        assertThat(RuleTests.lines(rule, sample("@GetMapping", changed))).hasSize(1);
        assertThat(RuleTests.lines(rule, sample("@GetMapping", changed.replace("body(1)", "build()")))).isEmpty();
    }

    @Test
    public void followsDelegationAndSwitchExpressionsAndRejectsAnInvalidStatusCode() {
        InvalidHttpStatusRule rule = new InvalidHttpStatusRule();
        String source = source("@GetMapping", "ResponseEntity<?>",
                "return switch (present ? 1 : 0) { case 1 -> make(200); default -> make(600); };",
                "private ResponseEntity<?> make(int status) { return ResponseEntity.status(status).build(); }");
        assertThat(RuleTests.lines(rule, source)).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("600", "599"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("600", "99"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("600", "100"))).isEmpty();
    }

    @Test
    public void usesTheActualProblemDetailStatusInsteadOfAssumingSuccess() {
        String source = source("@ExceptionHandler(IllegalArgumentException.class)", "ProblemDetail",
                "return problem(HttpStatus.BAD_REQUEST, \"detail\");",
                "private static ProblemDetail problem(HttpStatus code, String message) {"
                        + " return ProblemDetail.forStatusAndDetail(code, message); }");
        assertThat(RuleTests.lines(new SuccessfulExceptionResponseRule(), source)).isEmpty();
        String unknown = source.replace("HttpStatus.BAD_REQUEST", "externalCode()");
        assertThat(RuleTests.lines(new SuccessfulExceptionResponseRule(), unknown)).isEmpty();
        String different = source.replace("public ProblemDetail serve", "public ResponseEntity<?> serve")
                .replace("return problem(", "return ResponseEntity.ok(problem(").replace("\"detail\");", "\"detail\"));");
        assertThat(RuleTests.lines(new ProblemDetailStatusMismatchRule(), different)).hasSize(1);
        assertThat(RuleTests.lines(new ProblemDetailStatusMismatchRule(),
                different.replace("ok(problem", "status(400).body(problem"))).isEmpty();
    }

    @Test
    public void verifiesMutationsBeforeTheSnapshotAndKeepsHeadersSeparate() {
        String early = "HttpHeaders h = new HttpHeaders(); "
                + "if (present) { h.setAllow(java.util.Set.of(HttpMethod.GET)); } "
                + "else { h.set(\"Allow\", \"POST\"); } return ResponseEntity.status(405).headers(h).build();";
        MethodNotAllowedWithoutAllowRule rule = new MethodNotAllowedWithoutAllowRule();
        assertThat(RuleTests.lines(rule, sample("@GetMapping", early))).isEmpty();
        assertThat(RuleTests.lines(rule, sample("@GetMapping", early.replace("\"Allow\"", "\"Unrelated\"")))).hasSize(1);
        String late = "HttpHeaders h = new HttpHeaders(); ResponseEntity<?> result = ResponseEntity.status(405)"
                + ".headers(h).build(); h.set(\"Allow\", \"GET\"); return result;";
        assertThat(RuleTests.lines(rule, sample("@GetMapping", late))).hasSize(1);
        assertThat(RuleTests.lines(rule, sample("@GetMapping", late.replace(".headers(h)", ".headers(external())")))).isEmpty();
    }

    @Test
    public void trustsAChallengeOnlyWhenTheCorrectHeaderWasSet() {
        UnauthorizedWithoutChallengeRule rule = new UnauthorizedWithoutChallengeRule();
        String source = sample("@GetMapping",
                "return ResponseEntity.status(401).header(HttpHeaders.WWW_AUTHENTICATE, \"Bearer\").build();");
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("WWW_AUTHENTICATE", "AUTHORIZATION"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("\"Bearer\"", "\"  \""))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("401", "403").replace("WWW_AUTHENTICATE", "AUTHORIZATION"))).isEmpty();
    }

    @Test
    public void honorsTheLengthExceptionFor304AndCountsBytesInsteadOfUtf16Units() {
        String source = sample("@GetMapping", "return ResponseEntity.status(204).contentLength(0).build();");
        ForbiddenResponseLengthRule rule = new ForbiddenResponseLengthRule();
        assertThat(RuleTests.lines(rule, source)).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("204", "304"))).isEmpty();
        String label = "Мир";
        assertThat(label.getBytes(StandardCharsets.UTF_8)).hasSize(6);
        String bytes = sample("@GetMapping", "String title=\"Мир\"; byte[] b=title.getBytes(StandardCharsets.UTF_8);"
                + " return ResponseEntity.ok().contentLength(title.length()).body(b);");
        IncorrectContentLengthRule wrong = new IncorrectContentLengthRule();
        assertThat(RuleTests.lines(wrong, bytes)).hasSize(1);
        assertThat(RuleTests.lines(wrong, bytes.replace("title.length()", "b.length"))).isEmpty();
        assertThat(RuleTests.lines(wrong, bytes.replace("title.length()", "b.length + 1"))).hasSize(1);
        assertThat(RuleTests.lines(wrong, bytes.replace("title.length()", "6"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "120", "Sun, 06 Nov 1994 08:49:37 GMT",
            "Sunday, 06-Nov-94 08:49:37 GMT", "Sun Nov  6 08:49:37 1994"})
    public void acceptsHttpDatesAndUnsignedSeconds(String retry) {
        assertThat(HttpHeaderValues.validRetryAfter(retry)).isTrue();
        String source = sample("@GetMapping", "return ResponseEntity.status(503).header(\"retry-after\", \""
                + retry + "\").build();");
        assertThat(RuleTests.lines(new InvalidRetryAfterRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new InvalidRetryAfterRule(), source.replace("\"" + retry + "\"", "\"3s\""))).hasSize(1);
    }

    @Test
    public void distinguishesProtocolErrorsAndBadInputFromServerErrors() {
        String method = sample("@ExceptionHandler(HttpRequestMethodNotSupportedException.class)",
                "return ResponseEntity.status(404).build();");
        assertThat(RuleTests.lines(new WrongProtocolErrorStatusRule(), method)).hasSize(1);
        assertThat(RuleTests.lines(new WrongProtocolErrorStatusRule(), method.replace("404", "405"))).isEmpty();
        String input = sample("@ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)",
                "return ResponseEntity.internalServerError().build();");
        assertThat(RuleTests.lines(new ClientInputAsServerFailureRule(), input)).hasSize(1);
        assertThat(RuleTests.lines(new ClientInputAsServerFailureRule(), input.replace("Readable", "Writable"))).isEmpty();
        assertThat(RuleTests.lines(new SuccessfulExceptionResponseRule(),
                input.replace("internalServerError()", "ok()"))).hasSize(1);
    }

    @Test
    public void distinguishesLocationRecommendationFromAnHttpRequirement() {
        CreatedResourceWithoutLocationRule rule = new CreatedResourceWithoutLocationRule();
        String source = sample("@PostMapping", "return ResponseEntity.status(CREATED).body(\"123\");");
        assertThat(RuleTests.lines(rule, source)).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("PostMapping", "PutMapping"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("status(CREATED)", "created(URI.create(\"/orders/123\"))")))
                .isEmpty();
    }

    @Test
    public void ignoresNonRestCodeAndReportsOnlyRelevantStatusAnnotations() {
        String source = source("@GetMapping @ResponseStatus(code=GONE, reason=\"retired\")",
                "String", "return \"not sent\";", "");
        assertThat(RuleTests.lines(new IgnoredResponseWithReasonRule(), source)).hasSize(1);
        assertThat(RuleTests.lines(new IgnoredResponseWithReasonRule(),
                source.replace(", reason=\"retired\"", ""))).isEmpty();
        String conflict = sample("@GetMapping @ResponseStatus(ACCEPTED)", "return ResponseEntity.ok(\"done\");");
        assertThat(RuleTests.lines(new ConflictingResponseStatusRule(), conflict)).hasSize(1);
        assertThat(RuleTests.lines(new ConflictingResponseStatusRule(), conflict.replace("ACCEPTED", "OK"))).isEmpty();
        assertThat(RuleTests.lines(new ConflictingResponseStatusRule(), conflict.replace("@GetMapping", ""))).isEmpty();
        String shadow = sample("@GetMapping", "return ResponseEntity.status(204).body(\"example\");")
                + "class ResponseEntity<T> { public static ResponseEntity<String> status(int status) { return null; }"
                + " public ResponseEntity<String> body(String text) { return this; } }";
        assertThat(RuleTests.lines(new ForbiddenResponseBodyRule(), shadow)).isEmpty();
    }

    @Test
    public void doesNotMixOldStatusesOrEarlyExitsWithTheSurvivingBody() {
        ForbiddenResponseBodyRule rule = new ForbiddenResponseBodyRule();
        String code = sample("@GetMapping", """
                int status = 204;
                if (present) {
                    status = 200;
                }
                return ResponseEntity.status(status).body(present ? "ok" : null);
                """);
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("status = 200", "status = 205"))).hasSize(1);
        String delegated = source("@GetMapping", "ResponseEntity<?>", "return create(present);", """
                private ResponseEntity<?> create(boolean loaded) {
                    if (!loaded) {
                        return ResponseEntity.noContent().build();
                    }
                    return ResponseEntity.status(loaded ? 200 : 204).body("ok");
                }
                """);
        assertThat(RuleTests.lines(rule, delegated)).isEmpty();
        assertThat(RuleTests.lines(rule, delegated.replace("200 : 204", "204 : 200"))).hasSize(1);
    }
}
