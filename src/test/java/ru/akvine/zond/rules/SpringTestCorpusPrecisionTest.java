package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.TransactionalRollbackForCheckedExceptionRule;
import ru.akvine.zond.rules.resources.TransactionalHttpCallRule;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Проверка масштаба и структуры выборки без привязки правил к названиям исходного проекта. */
public class SpringTestCorpusPrecisionTest {
    private static final String JTA = "javax.transaction.Transactional";
    private static final String SPRING = "org.springframework.transaction.annotation.Transactional";
    private static final String TEST_DIR = "src/test/java/";
    private static final String MAIN_DIR = "src/main/java/";

    @Test
    public void checksBothBaseClassesAndAllGeneratedSitesWithLiveControls() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(MAIN_DIR + "Gateway.java", """
                class Gateway {
                    RestTemplate client;
                    public String fetch() { return client.getForObject("https://example.invalid", String.class); }
                }
                """);
        files.put(MAIN_DIR + "Production.java", """
                class Production {
                    Gateway gateway;
                    @Transactional public void fail() throws IOException { throw new IOException(); }
                    @Transactional public void send() { gateway.fetch(); }
                }
                """);
        files.put(TEST_DIR + "BaseOne.java", """
                @SpringBootTest class BaseOne {
                    @MockBean protected Gateway gateway;
                    public void success() { Mockito.when(gateway.fetch()).thenReturn("OK"); }
                    public void failure() { Mockito.when(gateway.fetch()).thenThrow(new IllegalStateException()); }
                }
                """);
        files.put(TEST_DIR + "BaseTwo.java", "@SpringBootTest class BaseTwo {}");
        files.put(TEST_DIR + "ControlTest.java", """
                @SpringBootTest class ControlTest {
                    @SpyBean Gateway gateway;
                    @Test @Transactional public void real() throws Exception { gateway.fetch(); }
                }
                """);
        int[] sizes = {13, 39, 21, 48, 120, 66, 3, 10};
        for (int group = 0; group < sizes.length; group++) {
            String name = "Group" + group + "Test";
            String base = group < 5 ? "BaseOne" : "BaseTwo";
            String annotation = group == 3 || group == 7 ? SPRING : JTA;
            files.put(TEST_DIR + name + ".java", generate(name, base, annotation, sizes[group], group == 4));
        }
        List<SourceFile> project = RuleTests.project(files);
        TransactionalRollbackForCheckedExceptionRule rule = new TransactionalRollbackForCheckedExceptionRule();
        List<Violation> rollback = project.stream().flatMap(source -> rule.check(source).stream()).toList();
        assertThat(rollback).extracting(Violation::file).containsExactly(Path.of(MAIN_DIR + "Production.java"));
        List<Violation> http = new TransactionalHttpCallRule().checkProject(project);
        assertThat(http).extracting(Violation::file).containsExactlyInAnyOrder(
                Path.of(MAIN_DIR + "Production.java"), Path.of(TEST_DIR + "ControlTest.java"));
    }

    private String generate(String name, String base, String annotation, int count, boolean withMocks) {
        StringBuilder body = new StringBuilder("class " + name + " extends " + base + " {\n");
        if (withMocks) {
            body.append("private void helper() { prepare(); }\nprivate void prepare() { success(); }\n");
        }
        for (int number = 0; number < count; number++) {
            body.append("@Test @").append(annotation).append(" public void scenario")
                    .append(number).append("() throws Exception { ");
            if (withMocks && number < 113) {
                String operation = number < 3 ? "helper" : number < 104 ? "success" : "failure";
                body.append(operation).append("();");
            }
            body.append(" }\n");
        }
        return body.append('}').toString();
    }
}
