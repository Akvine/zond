package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ExpiredGrpcDeadlineRule;
import ru.akvine.zond.rules.logical.GrpcSignalAfterTerminationRule;
import ru.akvine.zond.rules.logical.IgnoredGrpcConfigurationRule;
import ru.akvine.zond.rules.logical.MultipleUnaryGrpcResponsesRule;
import ru.akvine.zond.rules.logical.RetainedGrpcDeadlineRule;
import ru.akvine.zond.rules.logical.UnfinishedGrpcResponseRule;
import ru.akvine.zond.rules.logical.UntimedBlockingGrpcRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class GrpcContractsPrecisionTest {
    private static final String CLIENT = """
            import io.grpc.*;
            import java.util.concurrent.TimeUnit;
            import team.ledger.AccountsGrpc;
            class Client {
                public Object get(Channel channel, Query query) {
                    AccountsGrpc.AccountsBlockingStub source = AccountsGrpc.newBlockingStub(channel);
                    AccountsGrpc.AccountsBlockingStub client = source;
                    %s
                }
            }
            """;
    private static final String SCHEMA = """
            @@src/main/proto/accounts.proto
            syntax = "proto3";
            package api.v1;
            option java_package = "team.ledger";
            message Query { bool active = 1; }
            message Account { string id = 1; }
            service Accounts {
                rpc Load(Query) returns (Account);
                rpc Watch(Query) returns (stream Account);
            }
            """;
    private static final String SERVER = """
            import io.grpc.stub.StreamObserver;
            import team.ledger.AccountsGrpc;
            class Ledger extends AccountsGrpc.AccountsImplBase {
                @Override public void load(Query request, StreamObserver<Account> response) {
                    StreamObserver<Account> output = response;
                    %s
                }
            }
            """;
    private static final String NEXT = "output.onNext(account()); ";
    private static final String COMPLETE = "response.onCompleted(); ";
    private static final String ERROR = "output.onError(new IllegalStateException()); ";
    private final Rule expired = new ExpiredGrpcDeadlineRule();
    private final Rule ignored = new IgnoredGrpcConfigurationRule();
    private final Rule noDeadline = new UntimedBlockingGrpcRule();
    private final Rule retained = new RetainedGrpcDeadlineRule();
    private final EnterpriseRule count = new MultipleUnaryGrpcResponsesRule();
    private final EnterpriseRule last = new GrpcSignalAfterTerminationRule();
    private final EnterpriseRule open = new UnfinishedGrpcResponseRule();

    private void check(Rule rule, String action, boolean expected) {
        assertThat(RuleTests.lines(rule, CLIENT.formatted(action))).as("%s in %s", rule.code(), action)
                .hasSize(expected ? 1 : 0);
    }

    private List<Violation> response(EnterpriseRule rule, String action) {
        return rule.checkContext(sample(SERVER.formatted(action) + SCHEMA));
    }

    @ParameterizedTest
    @ValueSource(strings = {"withDeadlineAfter(1, TimeUnit.SECONDS)", "withWaitForReady()", "withCompression(\"gzip\")",
            "withDeadline(Deadline.after(3, TimeUnit.SECONDS))", "withMaxInboundMessageSize(65536)"})
    public void configurationsReturnNewInstances(String call) {
        check(ignored, "client." + call + "; return client.load(query);", true);
        check(ignored, "return client." + call + ".load(query);", false);
        check(ignored, "client = client." + call + "; return client.load(query);", false);
        check(ignored, "return () -> client." + call + ";", false);
        check(ignored, "CallOptions options = CallOptions.DEFAULT; options." + call + "; return options;", true);
        check(ignored, "if (false) { client." + call + "; } return query;", false);
        check(ignored, "MyStub local = build(); local." + call + "; return local;", false);
    }

    @Test
    public void expiredMustBeProvedByAConstant() {
        check(expired, "return client.withDeadlineAfter(-1, TimeUnit.MILLISECONDS).load(query);", true);
        check(expired, "final long wait = 2L - 2; return client.withDeadlineAfter(wait, TimeUnit.SECONDS);", true);
        check(expired, "Deadline d = Deadline.after(0, TimeUnit.HOURS); return client.withDeadline(d);", true);
        check(expired, "return CallOptions.DEFAULT.withDeadlineAfter(0, TimeUnit.SECONDS);", true);
        check(expired, "return client.withDeadlineAfter(1, TimeUnit.NANOSECONDS);", false);
        check(expired, "return client.withDeadlineAfter(calculate(), TimeUnit.SECONDS);", false);
        check(expired, "return client.withDeadline(Context.current().getDeadline());", false);
        check(expired, "return client.withDeadline(null);", false);
        check(expired, "return client.withDeadline(other.Deadline.after(0, TimeUnit.HOURS));", false);
        check(expired, "return client.withMaxInboundMessageSize(0);", false);
    }

    @Test
    public void preservesADeadlineThroughAliasesAndLooksAtTheActualReceiver() {
        check(noDeadline, "return client.load(query);", true);
        check(noDeadline, "return AccountsGrpc.newBlockingStub(channel).load(query);", true);
        check(noDeadline, "return client.withCompression(\"gzip\").load(query);", true);
        check(noDeadline, "return client.withDeadlineAfter(1, TimeUnit.SECONDS).load(query);", false);
        check(noDeadline, "AccountsGrpc.AccountsBlockingStub ready = client.withDeadlineAfter(1, TimeUnit.SECONDS);"
                + " return ready.load(query);", false);
        check(noDeadline, "client.withDeadlineAfter(1, TimeUnit.SECONDS); return client.load(query);", false);
        check(noDeadline, "return client.withInterceptors(deadlines).load(query);", false);
        check(noDeadline, "return client.withDeadline(null).load(query);", true);
        check(noDeadline, "return client.getCallOptions();", false);
        check(noDeadline, "return AccountsGrpc.newFutureStub(channel).load(query);", false);
        String supplied = CLIENT.formatted("return client.load(query);").replace("AccountsGrpc.newBlockingStub(channel)", "configured()");
        assertThat(RuleTests.lines(noDeadline, supplied)).isEmpty();
    }

    @Test
    public void avoidsStoringDeadlinesForLaterRequests() {
        String config = """
                import java.util.concurrent.TimeUnit;
                import io.grpc.Channel;
                class Remote {
                    private final AccountsGrpc.AccountsBlockingStub client;
                    public Remote(Channel channel) {
                        AccountsGrpc.AccountsBlockingStub stub = AccountsGrpc.newBlockingStub(channel);
                        AccountsGrpc.AccountsBlockingStub active = stub.withDeadlineAfter(3L, TimeUnit.SECONDS);
                        this.client = active;
                    }
                }
                """;
        assertThat(RuleTests.lines(retained, config)).hasSize(1);
        assertThat(RuleTests.lines(retained, config.replace("client = active", "client = stub"))).isEmpty();
        assertThat(RuleTests.lines(retained, config.replace("class Remote", "@RequestScope class Remote"))).isEmpty();
        String bean = """
                class Api {
                    @Bean public AccountsGrpc.AccountsBlockingStub client(Channel channel) {
                        return AccountsGrpc.newBlockingStub(channel).withDeadlineAfter(1L, TimeUnit.MINUTES);
                    }
                }
                """;
        assertThat(RuleTests.lines(retained, bean)).hasSize(1);
        assertThat(RuleTests.lines(retained, bean.replace("@Bean", "@Bean @Scope(\"prototype\")"))).isEmpty();
        assertThat(RuleTests.lines(retained, bean.replace("@Bean", ""))).isEmpty();
    }

    @Test
    public void followsOrderAndMutuallyExclusivePaths() {
        assertThat(response(last, ERROR + NEXT)).hasSize(1);
        assertThat(response(last, COMPLETE + ERROR)).hasSize(1);
        assertThat(response(last, COMPLETE + COMPLETE)).hasSize(1);
        assertThat(response(last, "if (request.getActive()) { " + ERROR + " } " + COMPLETE)).hasSize(1);
        assertThat(response(last, "if (request.getActive()) { " + ERROR + " return; } " + NEXT + COMPLETE)).isEmpty();
        assertThat(response(last, "if (request.getActive()) { " + ERROR + " } else { " + NEXT + COMPLETE + " }")).isEmpty();
        assertThat(response(last, "if (false) { " + ERROR + " } " + NEXT + COMPLETE)).isEmpty();
        String unrelated = SERVER.formatted(ERROR + NEXT).replace("io.grpc.stub.StreamObserver", "example.StreamObserver");
        assertThat(last.checkContext(sample(unrelated + SCHEMA))).isEmpty();
        String two = SERVER.formatted(ERROR + "other.onCompleted();")
                .replace("Account> response)", "Account> response, StreamObserver<Account> other)");
        assertThat(last.checkContext(sample(two))).isEmpty();
    }

    @Test
    public void multipleResponsesRequireAUniqueMatchingContract() {
        String body = NEXT + "response.onNext(account()); " + COMPLETE;
        String source = SERVER.formatted(body);
        assertThat(response(count, body)).hasSize(1);
        assertThat(response(count, "if (request.getActive()) { " + NEXT + " } else { " + NEXT + " } " + COMPLETE)).isEmpty();
        assertThat(count.checkContext(sample(source))).isEmpty();
        assertThat(count.checkContext(sample(source.replace("void load(", "void watch(") + SCHEMA))).isEmpty();
        assertThat(count.checkContext(sample(source.replace("team.ledger", "team.other") + SCHEMA))).isEmpty();
        assertThat(count.checkContext(sample(source + SCHEMA.replace("service Accounts", "service Customers")))).isEmpty();
        assertThat(count.checkContext(sample(source + SCHEMA + SCHEMA.replace("accounts.proto", "more.proto")))).isEmpty();
        assertThat(count.checkContext(sample(source + SCHEMA.replace("returns (Account)", "returns (stream Account)")))).isEmpty();
    }

    @Test
    public void missingCompletionRequiresANormalExitAndNoHandoff() {
        assertThat(response(open, NEXT)).hasSize(1);
        assertThat(response(open, NEXT + "if (request.getActive()) { return; } " + COMPLETE)).hasSize(1);
        assertThat(response(open, NEXT + COMPLETE)).isEmpty();
        assertThat(response(open, "try { " + NEXT + " } finally { " + COMPLETE + " }")).isEmpty();
        assertThat(response(open, NEXT + "finishElsewhere(output);")).isEmpty();
        assertThat(response(open, NEXT + "future.whenComplete((v, t) -> response.onCompleted());")).isEmpty();
        assertThat(response(open, NEXT + "throw new IllegalStateException();")).isEmpty();
        assertThat(open.checkContext(sample(SERVER.formatted(NEXT)))).isEmpty();
    }

    @Test
    public void settingsControlTheFlowTrace() {
        String body = ERROR + "\n" + NEXT;
        assertThat(response(last, body)).singleElement().satisfies(issue -> assertThat(issue.steps()).isEmpty());
        last.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(response(last, body)).singleElement().satisfies(issue -> {
            assertThat(issue.steps()).hasSize(2);
            assertThat(issue.steps().getFirst().line()).isLessThan(issue.steps().getLast().line());
        });
    }
}
