package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import accuracy.MethodRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;

public class ReflectiveMethodPrecisionTest {
    private static final String APP = "class App { public static void main(String[] args) {} }";

    private List<String> unused(String source) {
        return RuleTests.checkProject(new UnusedMethodRule(), Map.of("App.java", APP, "Jobs.java", source))
                .stream().map(Violation::message).toList();
    }

    @Test
    public void aPublicMemberInterfaceOfALibraryExportsItsOwnTypesAndMethods() {
        Map<String, String> library = Map.of("Client.java", """
                public interface Client {
                    interface Request {
                        Request param(String name);
                        Response send();
                        default int size() { return 1; }
                        static Request empty() { return null; }
                        interface Response { String body(); }
                    }
                    class Options { public void reset() {} }
                }
                """, "Internal.java", "class Internal { public void hidden() {} }");
        assertThat(RuleTests.checkProject(new UnusedClassRule(), library))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("'Internal'"));
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), library)).isEmpty();
    }

    @Test
    public void aNestedInterfaceInAnApplicationStillReportsDeadMethods() {
        assertThat(unused("""
                @Service public class Jobs {
                    private Options options;
                    public interface Options { void obsolete(); }
                }
                """)).singleElement().asString().contains("Options.obsolete");
    }

    @Test
    public void comparesRegistrationsAgainstActualInvocations() throws ReflectiveOperationException, IOException {
        assertThat(MethodRegistry.apply("twice", 4)).isEqualTo(8);
        assertThat(MethodRegistry.apply("negate", 4)).isEqualTo(-4);
        assertThatThrownBy(() -> MethodRegistry.apply("internal", 4)).isInstanceOf(NullPointerException.class);
        String registry = Files.readString(Path.of("src/test/java/accuracy/MethodRegistry.java"));
        Map<String, String> files = Map.of("MethodRegistry.java", registry, "App.java", """
                package accuracy;
                public class App {
                    public static void main(String[] args) throws Exception { MethodRegistry.apply(args[0], 10); }
                }
                """);
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), files))
                .extracting(Violation::message).satisfiesExactlyInAnyOrder(
                        issue -> assertThat(issue).contains("Operations.instanceOnly"),
                        issue -> assertThat(issue).contains("Operations.internal"));
    }

    @Test
    public void aMetadataDumpIsNotARegistration() {
        assertThat(unused("""
                @Service class Jobs {
                    Jobs() {
                        Arrays.stream(Handlers.class.getDeclaredMethods()).map(Method::getName).forEach(System.out::println);
                    }
                }
                class Handlers { public void retire() {} }
                """)).singleElement().asString().contains("Handlers.retire");
    }

    @Test
    public void aDeadRegistrationDoesNotBecomeAnEntryPoint() {
        assertThat(unused("""
                @Service class Jobs {
                    public void obsolete() {
                        Arrays.stream(Handlers.class.getDeclaredMethods())
                            .collect(Collectors.toMap(Method::getName, Function.identity()));
                    }
                }
                class Handlers { public static void retire() {} }
                """)).hasSize(2).anyMatch(issue -> issue.contains("Handlers.retire"));
    }

    @Test
    public void aRegistryDoesNotReachTheSameMethodInAnotherClass() {
        assertThat(unused("""
                @Service class Jobs {
                    Map<String,Method> methods = Arrays.stream(Handlers.class.getDeclaredMethods())
                            .filter(callback -> Modifier.isPublic(callback.getModifiers()))
                            .collect(Collectors.toMap(callback -> callback.getName(), value -> value));
                    public static void dispatch() {}
                }
                class Handlers { public static void dispatch() {} }
                """)).singleElement().asString().contains("Jobs.dispatch");
    }

    @Test
    public void aLoopInvokesOnlyMatchingPublicMethodsIncludingInheritedOnes() {
        assertThat(unused("""
                @Service class Jobs {
                    Jobs() throws Exception {
                        for (Method method : Handlers.class.getMethods()) {
                            if (method.getName().startsWith("task") && method.getParameterCount() == 0) {
                                method.invoke(new Handlers());
                            }
                        }
                    }
                }
                class Base { public void taskOne() {} }
                class Handlers extends Base {
                    public void taskTwo() {}
                    public void taskThree(int i) {}
                    protected void taskHidden() {}
                    public void other() {}
                }
                """)).hasSize(3)
                .anyMatch(issue -> issue.contains("taskHidden"))
                .anyMatch(issue -> issue.contains("taskThree"))
                .anyMatch(issue -> issue.contains("Handlers.other"));
    }

    @Test
    public void aNameIndexOfMetadataAndAnUnrelatedInvocationKeepFindings() {
        assertThat(unused("""
                @Service class Jobs {
                    Map<String,Integer> sizes = Arrays.stream(Handlers.class.getDeclaredMethods())
                            .collect(Collectors.toMap(Method::getName, Method::getParameterCount));
                    Jobs(Method other) throws Exception {
                        for (Method method : Handlers.class.getDeclaredMethods()) {
                            other.invoke(null, method.getName());
                        }
                    }
                }
                class Handlers { public static void unused() {} }
                """)).singleElement().asString().contains("Handlers.unused");
    }
}
