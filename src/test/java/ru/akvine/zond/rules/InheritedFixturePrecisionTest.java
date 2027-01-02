package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.codesmell.DuplicateStringLiteralRule;
import ru.akvine.zond.rules.exceptions.GenericExceptionRule;
import ru.akvine.zond.rules.logical.ConstraintWithoutValidatedRule;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.optional.JupiterTestInfo;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class InheritedFixturePrecisionTest {
    private static final String PARENT = """
            package fixture;
            import org.junit.jupiter.params.ParameterizedTest;
            public class Fixture {
                @ParameterizedTest
                protected @interface ServerTest {}
            }
            """;
    private static final String CHILD = """
            package api;
            import fixture.Fixture;
            import org.junit.jupiter.api.TestInfo;
            public class RequestTest extends Parent {
                @ServerTest public void request(TestInfo info) {
                    check("X-Example-Envelope");
                    check("X-Example-Envelope");
                    check("X-Example-Envelope");
                    info.getTestMethod().get();
                }
            }
            class Parent extends Fixture {}
            """;

    public SourceFile child(String fixture, String child) {
        List<SourceFile> files = RuleTests.project(Map.of("fixture/Fixture.java", fixture, "api/RequestTest.java", child));
        return files.stream().filter(source -> source.path().endsWith("RequestTest.java")).findFirst().orElseThrow();
    }

    @Test
    public void inheritsAComposedAnnotationAcrossSourceDirectories() {
        SourceFile test = child(PARENT, CHILD);
        MethodDeclaration method = test.nodesOf(MethodDeclaration.class).getFirst();
        assertThat(TestClasses.isTestMethod(method)).isTrue();
        assertThat(JupiterTestInfo.perTest(method)).isTrue();
        assertThat(new DuplicateStringLiteralRule().check(test)).isEmpty();
    }

    @Test
    public void annotationsThatCannotBeInheritedDoNotMakeProductionCodeATest() {
        for (SourceFile test : List.of(
                child(PARENT.replace("protected", "private"), CHILD),
                child(PARENT.replace("protected ", ""), CHILD),
                child(PARENT, CHILD.replace("extends Fixture", "")),
                child(PARENT, CHILD.replace("extends Parent {", "extends Parent { public @interface ServerTest {}")))) {
            assertThat(TestClasses.isTestMethod(test.nodesOf(MethodDeclaration.class).getFirst())).isFalse();
            assertThat(new DuplicateStringLiteralRule().check(test)).hasSize(1);
        }
    }

    @Test
    public void siblingFixturesInJupiterNestedContainersAreTestCode() {
        String source = """
                import org.junit.jupiter.api.Nested;
                class Outer {
                    @Nested class Group {
                        @Test public void run() {}
                    }
                    public static class Stub {
                        public void fake() throws Throwable { throw new RuntimeException("test"); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new GenericExceptionRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new GenericExceptionRule(),
                source.replace("org.junit.jupiter.api.Nested", "model.Nested"))).containsExactly(7, 7);
    }

    @Test
    public void emptyMvcMetadataInATestHasNoValidationProxy() {
        String controller = """
                @Component @RestController public static class Controller {
                    public void endpoint(@Valid Person person) { %s }
                }
                """;
        String code = "class Tests { @Test public void inspect() {} " + controller + " }";
        ConstraintWithoutValidatedRule rule = new ConstraintWithoutValidatedRule();
        Path test = Path.of("src/test/java/Tests.java");
        assertThat(RuleTests.check(rule, test, code.formatted(""))).isEmpty();
        assertThat(RuleTests.check(rule, test, code.formatted("save(person);"))).hasSize(1);
        assertThat(RuleTests.check(rule, Path.of("src/main/java/Service.java"), code.formatted(""))).hasSize(1);
        assertThat(RuleTests.check(rule, test, code.formatted("").replace("@Test", ""))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"return join.proceed();", "return join.proceed(args);",
            "try { return join.proceed(); } catch (Exception e) { return null; }",
            "try { return join.proceed(); } catch (Throwable ex) { throw ex; }"})
    public void unhandledAdviceCanPropagateThrowableEvenWithoutTheAspectJar(String body) {
        String source = advice(body);
        assertThat(RuleTests.lines(new GenericExceptionRule(), source)).isEmpty();
    }

    @Test
    public void implementedOrFullyCaughtOperationsHaveTheirOwnExceptionContract() {
        String caught = advice("try { return join.proceed(); } catch (Throwable e) { return null; }");
        assertThat(RuleTests.lines(new GenericExceptionRule(), caught)).containsExactly(3);
        assertThat(RuleTests.lines(new GenericExceptionRule(), advice("return join.proceed();")
                .replace("org.aspectj.lang", "custom"))).containsExactly(3);
        assertThat(RuleTests.lines(new GenericExceptionRule(), advice("return null;"))).containsExactly(3);
    }

    public String advice(String body) {
        return """
                import org.aspectj.lang.ProceedingJoinPoint;
                class Advice {
                    public Object invoke(ProceedingJoinPoint join, Object[] args) throws Throwable {
                        %s
                    }
                }
                """.formatted(body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"@vendor.Test", "@vendor.ParameterizedTest", "@vendor.TestTemplate", "@vendor.TestFactory"})
    public void aForeignAnnotationDoesNotHideProductionCode(String annotation) {
        String body = "public class Service { %s public void run() throws Throwable {} }".formatted(annotation);
        assertThat(RuleTests.lines(new GenericExceptionRule(), body)).containsExactly(1);
        String template = "import vendor.TestTemplate; @TestTemplate @interface Endpoint {} "
                + "class Controller { @Endpoint public void run() throws Throwable {} }";
        assertThat(RuleTests.lines(new GenericExceptionRule(), template)).containsExactly(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.junit.Test", "org.junit.jupiter.api.Test", "org.testng.annotations.Test",
            "org.junit.jupiter.api.TestTemplate", "org.junit.jupiter.params.ParameterizedTest"})
    public void supportedRunnersRetainTheirOwnFixtures(String annotation) {
        String body = "public class Suite { @%s public void run() throws Throwable {} }".formatted(annotation);
        assertThat(RuleTests.lines(new GenericExceptionRule(), body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.junit.runner.RunWith", "org.junit.jupiter.api.extension.ExtendWith",
            "org.junit.jupiter.api.ClassTemplate", "org.junit.jupiter.params.ParameterizedClass",
            "org.testng.annotations.Test"})
    public void cachedAndDirectClassificationUseTheSameAnnotationOwner(String type) {
        String body = "@%s class Suite { public void run() throws Throwable {} }";
        for (String annotation : List.of(type, "vendor." + type.substring(type.lastIndexOf('.') + 1))) {
            SourceFile source = RuleTests.project(Map.of("Suite.java", body.formatted(annotation))).getFirst();
            boolean expected = annotation.equals(type);
            assertThat(TestClasses.isTestClass(source.unit().getType(0))).isEqualTo(expected);
            TestClasses.index(source.unit().getType(0));
            assertThat(TestClasses.isInside(source.nodesOf(MethodDeclaration.class).getFirst())).isEqualTo(expected);
        }
    }
}
