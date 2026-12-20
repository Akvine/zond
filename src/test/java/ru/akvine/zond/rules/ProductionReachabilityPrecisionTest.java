package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ProductionReachabilityPrecisionTest {
    private static final String APP = """
            @SpringBootApplication public class App {
                public static void main(String[] args) {
                    new Jobs().installed();
                }
            }
            """;

    @Test
    public void distinguishesAReachableMethodFromATestHelperAndAnOrphan() {
        Map<String, String> files = Map.of(
                "app/src/main/java/App.java", APP,
                "app/src/main/java/Jobs.java", """
                        public class Jobs {
                            public void installed() {}
                            public void testedOnly() {}
                            public void orphan() {}
                            @Scheduled(fixedRate=1000) public void scheduled() { worker(); }
                            public void worker() {}
                            @VisibleForTesting public void fixture() {}
                        }
                        """,
                "app/src/test/java/JobsTest.java", """
                        public class JobsTest {
                            @Test public void runs() {
                                Jobs jobs = new Jobs();
                                jobs.testedOnly();
                                jobs.installed();
                                jobs.fixture();
                                jobs.worker();
                            }
                        }
                        """);
        List<Violation> findings = RuleTests.checkProject(new UnusedMethodRule(), files);
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(3, 4);
        assertThat(findings).filteredOn(item -> item.line() == 3).singleElement().satisfies(item -> {
            assertThat(item.message()).contains("только в тестах", "JobsTest");
            assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION);
        });
        assertThat(findings).filteredOn(item -> item.line() == 4).singleElement()
                .satisfies(item -> assertThat(item.message()).doesNotContain("только в тестах"));
    }

    @Test
    public void publicLibraryContractAndFrameworkEntryPointsAreNotMarkedAsOrphans() {
        Map<String, String> files = Map.of(
                "lib/src/main/java/Api.java", """
                        public class Api {
                            public String describe() { return "v1"; }
                            @Scheduled(cron="0 * * * * *") public void scheduled() {}
                        }
                        """,
                "lib/src/test/java/ApiTest.java", "class ApiTest { @Test public void test() { new Api().describe(); } }");
        assertThat(RuleTests.checkProject(new UnusedClassRule(), files)).isEmpty();
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), files)).isEmpty();
    }

    @Test
    public void reportsOneClassForATestOnlyClusterWithoutRepeatingMethods() {
        Map<String, String> files = Map.of(
                "app/src/main/java/App.java", "@SpringBootApplication class App {}",
                "app/src/main/java/Parser.java", "class Parser { public int read() { return new Reader().value(); } }",
                "app/src/main/java/Reader.java", "class Reader { public int value() { return 7; } }",
                "app/src/test/java/ParserTest.java", "class ParserTest { @Test public void read() { new Parser().read(); } }");
        assertThat(RuleTests.checkProject(new UnusedClassRule(), files)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("Parser", "Reader", "только в тестах"));
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), files)).isEmpty();
    }

    @Test
    public void aTestPayloadCannotMakeAnUnusedProductionOverloadOrClassReachable() {
        Map<String, String> files = Map.of(
                "app/src/main/java/App.java", """
                        @SpringBootApplication public class App {
                            public static void main(String[] args) { new Payload().message("code", 2); }
                        }
                        """,
                "app/src/main/java/Payload.java", """
                        public class Payload {
                            public String message(String code) { return code; }
                            public String message(String code, int size) { return code.repeat(size); }
                        }
                        """,
                "app/src/main/java/Orphan.java", "public class Orphan {}",
                "app/src/test/java/JsonTest.java", """
                        public class JsonTest {
                            private static final String FIELD = "message";
                            @Test @DisplayName("Orphan") public void parse() {
                                assertEquals("Orphan", read(FIELD));
                            }
                        }
                        """);
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), files))
                .singleElement().satisfies(item -> assertThat(item.message()).contains("message(String)", "нигде"));
        assertThat(RuleTests.checkProject(new UnusedClassRule(), files))
                .singleElement().satisfies(item -> assertThat(item.message()).contains("Orphan", "нигде"));
    }

    @Test
    public void reflectionFromTestsKeepsOnlyTheRequestedOverloadAndTheIndirectLookup() {
        Map<String, String> files = Map.of(
                "app/src/main/java/App.java", APP,
                "app/src/main/java/Jobs.java", """
                        public class Jobs {
                            public void installed() {}
                            public void read() {}
                            public void read(int index) {}
                            public void persist() {}
                        }
                        """,
                "app/src/test/java/JobsTest.java", """
                        public class JobsTest {
                            private static final String ACTION = "persist";
                            @Test public void setup() throws Exception {
                                Jobs.class.getDeclaredMethod("read", int.class);
                                ReflectionTestUtils.invokeMethod(new Jobs(), ACTION);
                            }
                        }
                        """);
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), files))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("read()", "нигде"));
    }

    @Test
    public void directTestInvocationOfAnInterfaceMethodIsDistinctFromAnUnusedOverload() {
        Map<String, String> files = Map.of(
                "app/src/main/java/App.java", "@SpringBootApplication public class App { private Delivery delivery; }",
                "app/src/main/java/Delivery.java", """
                        public interface Delivery {
                            void send(byte[] data);
                            void send(String body, int priority);
                        }
                        """,
                "app/src/test/java/DeliveryTest.java", """
                        public class DeliveryTest {
                            private Delivery delivery;
                            @Test public void send() { delivery.send(new byte[8]); }
                        }
                        """);
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), files))
                .extracting(Violation::message).satisfiesExactlyInAnyOrder(
                        message -> assertThat(message).contains("Delivery.send(byte[])", "только в тестах", "DeliveryTest"),
                        message -> assertThat(message).contains("send(String, int)", "нигде"));
    }
}
