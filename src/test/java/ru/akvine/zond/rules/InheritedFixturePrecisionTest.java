package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.FieldInjectionRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class InheritedFixturePrecisionTest {
    @Test
    public void baseFixtureInheritsSpringTestContextButTestHelperStillUsesConstructorInjection() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "src/test/java/Fixture.java", "@SpringBootTest abstract class Fixture {}",
                "src/test/java/AbstractEndpoint.java",
                "abstract class AbstractEndpoint extends Fixture { @Autowired Clock clock; }",
                "src/test/java/ApiSupport.java",
                "abstract class ApiSupport extends AbstractEndpoint { @Autowired Repository repo; }",
                "src/test/java/ApiSupportTest.java",
                "class ApiSupportTest extends ApiSupport { @Test public void send() {} }",
                "src/test/java/ServiceHelper.java",
                "class ServiceHelper extends Helper { @Autowired Repository real; }",
                "src/main/java/Helper.java", "class Helper {}",
                "src/main/java/UserTest.java", "class UserTest { @Autowired Clock other; }"));
        FieldInjectionRule rule = new FieldInjectionRule();
        assertThat(files.stream().flatMap(source -> rule.check(source).stream()))
                .extracting(finding -> finding.file().getFileName().toString())
                .containsExactlyInAnyOrder("ServiceHelper.java", "UserTest.java");
    }

    @Test
    public void recommendationAccountsForFinalFieldsAndOptionalDependencies() {
        List<Violation> findings = RuleTests.check(new FieldInjectionRule(), """
                class Sender {
                    @Resource(name = "routes") private final Map routes;
                    @Autowired(required = false) private Tracer tracer;
                    public Sender(Map routes) { this.routes = routes; }
                }
                """);
        assertThat(findings).hasSize(2);
        assertThat(findings.getFirst().message()).contains("уже final").doesNotContain("сделать final");
        assertThat(findings.getLast().message()).contains("необязательность");
    }
}
