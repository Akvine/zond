package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.security.UnboundedRequestCollectionRule;
import ru.akvine.zond.rules.support.privacy.PrivateDataIndex;
import ru.akvine.zond.rules.support.privacy.SensitiveFindings;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ClientBoundaryPrecisionTest {
    private static final String REQUEST = """
            record ExportRequest(List<String> codes) {}
            @FeignClient("remote") interface ExportClient {
                @PostMapping("/export") void send(@RequestBody ExportRequest batch);
            }
            class Exporter {
                private ExportClient client;
                public void run(List<String> codes) {
                    client.send(new ExportRequest(codes));
                }
            }
            """;
    private static final String VIEW = """
            <view xmlns="http://jmix.io/schema/flowui/view">
              <layout>
                <loginForm id="form">
                  <form username="msg://login.username" password="msg://login.password"/>
                  <errorMessage title="msg://error.title" password="msg://error.invalidPassword"/>
                </loginForm>
              </layout>
            </view>
            """;

    public static List<Integer> inputWarnings(String source) {
        return RuleTests.lines(new UnboundedRequestCollectionRule(), source);
    }

    public static List<Integer> xmlWarnings(String xml) {
        SensitiveFindings found = new SensitiveFindings(Path.of("view.xml"));
        PrivateDataIndex.read("view.xml", xml.lines().toList(), found, true);
        List<SensitiveFindings.Finding> all = new ArrayList<>();
        found.collect(all);
        return all.stream().map(SensitiveFindings.Finding::line).toList();
    }

    @Test
    public void requestCreatedForRemoteClientIsOutbound() {
        assertThat(inputWarnings(REQUEST)).isEmpty();
        String dto = REQUEST.replace("record ExportRequest(List<String> codes) {}",
                "class ExportRequest { List<String> codes; public ExportRequest(List<String> ids) { codes = ids; } }");
        assertThat(inputWarnings(dto)).isEmpty();
    }

    @Test
    public void httpExchangeInterfaceAlsoSendsRequests() {
        String http = REQUEST.replace("@FeignClient(\"remote\")", "").replace("@PostMapping", "@PostExchange");
        assertThat(inputWarnings(http)).isEmpty();
    }

    @Test
    public void exportedDtoMayAlsoBeDeserializedOrExposed() {
        assertThat(inputWarnings(REQUEST + "class Reader { Object type = ExportRequest.class; }"))
                .containsExactly(1);
        assertThat(inputWarnings(REQUEST + "class Reader { public void accept(ExportRequest value) {} }"))
                .containsExactly(1);
        String receiver = REQUEST + """
                @RestController class Imports {
                    @PostMapping public void receive(@RequestBody ExportRequest input) {}
                }
                """;
        assertThat(inputWarnings(receiver)).containsExactly(1);
    }

    @Test
    public void abstractContractsAndMissingConstructionKeepUncertainty() {
        assertThat(inputWarnings(REQUEST.replace("@FeignClient(\"remote\")", ""))).containsExactly(1);
        assertThat(inputWarnings(REQUEST.replace("new ExportRequest(codes)", "load()"))).containsExactly(1);
        String helper = REQUEST.replace("void send", "default void send").replace("batch);", "batch) {}");
        assertThat(inputWarnings(helper)).containsExactly(1);
    }

    @Test
    public void inboundBindingInsideAGenericContainerHasPriority() {
        String wrapped = REQUEST + "class Reader { public void accept(List<ExportRequest> data) {} }";
        assertThat(inputWarnings(wrapped)).containsExactly(1);
        assertThat(inputWarnings(wrapped.replace("List<ExportRequest>", "List<? extends ExportRequest>")))
                .containsExactly(1);
        assertThat(inputWarnings(wrapped.replace("List<ExportRequest>", "List<? super ExportRequest>")))
                .containsExactly(1);
    }

    @Test
    public void serializedLocalRecordIsLikeAnOrdinaryClass() {
        String sender = """
                record UploadRequest(List<String> items) {}
                class Client {
                    public void send(List<String> data) {
                        UploadRequest body = new UploadRequest(data);
                        post(mapper.writeValueAsString(body));
                    }
                }
                """;
        assertThat(inputWarnings(sender)).isEmpty();
        assertThat(inputWarnings(sender.replace("writeValueAsString", "unresolved"))).containsExactly(1);
    }

    @Test
    public void outboundOnlyTypeDoesNotExcuseAnUnrelatedInput() {
        assertThat(inputWarnings(REQUEST + "record ImportRequest(Set<String> names) {}"))
                .containsExactly(11);
    }

    @Test
    public void clientContractDoesNotOverrideAnIncomingListenerParameter() {
        String listener = REQUEST + """
                class Receiver {
                    @KafkaListener(topics = "batch")
                    public void receive(ExportRequest value) {}
                }
                """;
        assertThat(inputWarnings(listener)).containsExactly(1);
    }

    @Test
    public void loginMessageKeysArePresentationText() {
        assertThat(xmlWarnings(VIEW)).isEmpty();
        assertThat(xmlWarnings(VIEW.replace("http://", "https://"))).isEmpty();
    }

    @Test
    public void unrelatedXmlElementsRemainChecked() {
        assertThat(xmlWarnings(VIEW.replace("loginForm", "connection"))).containsExactly(4, 5);
        assertThat(xmlWarnings(VIEW.replace("jmix.io", "example.invalid"))).containsExactly(4, 5);
        assertThat(xmlWarnings(VIEW.replace("<form ", "<dataSource "))).containsExactly(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"actualValue245!", "msg://", "msg://name with spaces", "msg://label:fixedValue"})
    public void literalValuesAndMalformedReferencesStillNeedReview(String value) {
        assertThat(xmlWarnings(VIEW.replace("msg://login.password", value))).containsExactly(4);
    }

    @Test
    public void textAndRealSettingsInTheSameDocumentAreIndependent() {
        String mixed = VIEW.replace("</layout>", "<connection password=\"testValue1234!\"/></layout>");
        assertThat(xmlWarnings(mixed)).containsExactly(7);
    }
}
