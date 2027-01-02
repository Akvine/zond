package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class PatternReceiverPrecisionTest {
    private static final String PROGRAM = """
            package probe;

            public class Router {
                public @interface FeignClient {}
                @FeignClient public interface RemoteClient { void send(); }
                public interface Aware { void configure(); }
                public interface View {}
                public static int calls;
                public static RemoteClient client = () -> calls++;
                public static class Plain implements Aware, View {
                    public void configure() {}
                }
                public static class Remote implements Aware {
                    public void configure() { client.send(); }
                }
                public static void initialize(Object candidate) {
                    if (candidate instanceof Aware target) {
                        target.configure();
                    }
                }
                public static void run(View view, Object unknown, int n) {
                    for (int i = 0; i < n; i++) {
                        initialize(view);
                    }
                }
                public static int execute() {
                    calls = 0;
                    run(new Plain(), new Remote(), 13);
                    return calls;
                }
            }
            """;

    public static boolean repeated(String source) {
        return !RuleTests.check(new HttpCallInLoopRule(), source).isEmpty();
    }

    public static void verify(Path temp, String source, int calls) throws Exception {
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, Map.of("probe/Router.java", source))) {
            assertThat(compiled.loadClass("probe.Router").getMethod("execute").invoke(null)).isEqualTo(calls);
        }
        assertThat(repeated(source)).isEqualTo(calls > 0);
    }

    @Test
    public void widenedParameterStillCarriesTheCallerContract(@TempDir Path temp) throws Exception {
        verify(temp, PROGRAM, 0);
    }

    @Test
    public void distinctArgumentOfTheSameMethodCanMakeARequest(@TempDir Path temp) throws Exception {
        verify(temp, PROGRAM.replace("initialize(view)", "initialize(unknown)"), 13);
    }

    @Test
    public void oneImplementationMaySatisfyBothInterfaces(@TempDir Path temp) throws Exception {
        String source = PROGRAM.replace("Remote implements Aware", "Remote implements Aware, View")
                .replace("run(new Plain()", "run(new Remote()");
        verify(temp, source, 13);
    }

    @Test
    public void exactConstructionEliminatesOtherCompatibleSubtypes(@TempDir Path temp) throws Exception {
        String source = PROGRAM.replace("Remote implements Aware", "Remote implements Aware, View")
                .replace("initialize(view)", "initialize(new Plain())");
        verify(temp, source, 0);
    }

    @Test
    public void widenedParameterPassedThroughAnotherMethod(@TempDir Path temp) throws Exception {
        String source = PROGRAM.replace("initialize(view)", "enter(unknown, view)")
                .replace("public static int execute()", """
                        public static void enter(Object fallback, Object value) { initialize(value); }
                        public static int execute()""");
        verify(temp, source, 0);
    }

    @Test
    public void alternativeArgumentReopensTheSameMethod(@TempDir Path temp) throws Exception {
        String source = PROGRAM.replace("initialize(view);", "initialize(view); initialize(unknown);");
        verify(temp, source, 13);
    }

    @Test
    public void reassignmentOfPatternVariableBreaksTheBinding(@TempDir Path temp) throws Exception {
        verify(temp, PROGRAM.replace("target.configure();", "target = new Remote(); target.configure();"), 13);
    }

    @Test
    public void reassignmentBeforePatternBreaksTheBinding(@TempDir Path temp) throws Exception {
        verify(temp, PROGRAM.replace("if (candidate", "candidate = new Remote(); if (candidate"), 13);
    }

    @Test
    public void namedTypesWithTheSameShortNameStaySeparate(@TempDir Path temp) throws Exception {
        String source = PROGRAM.replace("interface View {}", """
                interface View {}
                    public static class Other { public interface View {} }""")
                .replace("Remote implements Aware", "Remote implements Aware, Other.View");
        verify(temp, source, 0);
    }

    @Test
    public void matchingDefaultImplementationIsStillReachable(@TempDir Path temp) throws Exception {
        String source = PROGRAM.replace("void configure();", "default void configure() { client.send(); }")
                .replace("public void configure() {}", "");
        verify(temp, source, 13);
    }

    @Test
    public void inheritedImplementationRemainsVisible(@TempDir Path temp) throws Exception {
        String source = PROGRAM.replace("Plain implements Aware, View", "Plain extends Remote implements View")
                .replace("public void configure() {}", "");
        verify(temp, source, 13);
    }

    @Test
    public void independentSubjectOfTheTypeTestStillMakesARequest(@TempDir Path temp) throws Exception {
        String source = PROGRAM.replace("if (candidate", "Object other = new Remote(); if (other");
        verify(temp, source, 13);
    }
}
