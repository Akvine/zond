package ru.akvine.zond.rules;

import com.github.javaparser.ast.stmt.CatchClause;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

public class ExceptionTransferPrecisionTest {
    public record Scenario(String members, String steps, String thrown) {
        public Scenario(String steps, String thrown) {
            this("", steps, thrown);
        }

        public String program(String name, boolean keep, boolean saved) {
            String exit;
            if (thrown.isEmpty()) {
                exit = "";
            } else if (saved) {
                exit = "RuntimeException result = " + thrown + "; throw result;";
            } else {
                exit = "throw " + thrown + ";";
            }
            return """
                    package probes;
                    import java.util.*;
                    import java.util.function.*;
                    import java.util.concurrent.*;
                    public class %s {
                        %s
                        public static void run(IllegalStateException input) {
                            try {
                                throw input;
                            } catch (IllegalStateException caught) {
                                %s
                                %s
                                %s
                            }
                        }
                    }
                    """.formatted(name, members, saved ? "IllegalStateException copy = caught;" : "", steps, exit)
                    .replace("OWNER", name).replace("KEEP", Boolean.toString(keep))
                    .replace("INDEX", keep ? "1" : "2").replace("MODE", keep ? "\"save\"" : "\"skip\"")
                    .replace("VALUE", keep ? "ORIGINAL" : "OTHER").replace("INVERSE", keep ? "OTHER" : "ORIGINAL")
                    .replace("ORIGINAL", saved ? "copy" : "caught")
                    .replace("OTHER", "new IllegalStateException(\"other\")");
        }
    }

    public static Scenario cause(String expression) {
        return new Scenario("", "new RuntimeException(" + expression + ")");
    }

    public static Scenario constructor(String body, String args) {
        return new Scenario("public static final class Wrapper extends RuntimeException { " + body + " }",
                "", "new Wrapper(" + args + ")");
    }

    public static Scenario factory(String declaration, String call) {
        return new Scenario(declaration, "", call);
    }

    public static List<Scenario> cases() {
        List<Scenario> samples = new ArrayList<>();
        for (String expression : List.of(
                "Objects.requireNonNull(VALUE)", "Objects.requireNonNull(VALUE, \"required\")",
                "Objects.requireNonNullElse(VALUE, INVERSE)", "Objects.requireNonNullElse(null, VALUE)",
                "Objects.requireNonNullElseGet((Throwable)null, () -> VALUE)",
                "RuntimeException.class.cast(VALUE)", "Optional.of(VALUE).get()",
                "Optional.ofNullable(VALUE).orElseThrow()", "Optional.ofNullable(VALUE).orElse(INVERSE)",
                "Optional.<Throwable>empty().orElseGet(() -> VALUE)",
                "switch (INDEX) { case 1 -> ORIGINAL; default -> OTHER; }",
                "new CompletionException(new ExecutionException(VALUE))")) {
            samples.add(cause(expression));
        }
        String wrapper = "RuntimeException wrapper = new RuntimeException(); ";
        String captured = "Throwable initial = VALUE; ";
        String changed = " initial = INVERSE;";
        samples.addAll(List.of(
                new Scenario(captured + "Throwable[] errors = {initial};" + changed, "new RuntimeException(errors[0])"),
                new Scenario(captured + "List<Throwable> errors = List.of(initial);" + changed,
                        "new RuntimeException(errors.get(0))"),
                new Scenario(captured + "Optional<Throwable> value = Optional.of(initial);" + changed,
                        "new RuntimeException(value.orElseThrow())"),
                new Scenario("public record Box(Throwable value) {}", captured + "Box box = new Box(initial);" + changed,
                        "new RuntimeException(box.value())"),
                new Scenario("public static final class Box { private final Throwable error;"
                        + " public Box(Throwable t) { error = t; } public Throwable value() { return error; } }",
                        "Box box = new Box(VALUE);", "new RuntimeException(box.value())"),
                new Scenario("Object[] args = {VALUE, INVERSE};", "new RuntimeException((Throwable)args[0])"),
                new Scenario("Map<String,Throwable> args = Map.of(\"key\", VALUE);", "new RuntimeException(args.get(\"key\"))"),
                new Scenario("List<Throwable> list = new ArrayList<>(); list.add(INVERSE);"
                        + " List<Throwable> alias = list; alias.set(0, VALUE);", "new RuntimeException(list.get(0))"),
                new Scenario("Map<String,Throwable> map = new HashMap<>(); map.put(\"a\", VALUE); map.put(\"b\", INVERSE);",
                        "new RuntimeException(map.get(\"a\"))"),
                new Scenario("", "new RuntimeException(\"wrapped\") { { addSuppressed(VALUE); } }"),
                new Scenario(wrapper + "try { throw wrapper; } finally { wrapper.initCause(VALUE); }", ""),
                new Scenario("try { throw new RuntimeException(VALUE); } catch (RuntimeException nested) { throw nested; }", ""),
                new Scenario(wrapper + "switch (INDEX) { case 1 -> wrapper.initCause(ORIGINAL);"
                        + " default -> wrapper.initCause(null); }", "wrapper"),
                new Scenario(wrapper + "if (!KEEP) { wrapper.addSuppressed(OTHER); }"
                        + " else { wrapper.addSuppressed(ORIGINAL); }", "wrapper"),
                new Scenario("", "switch (INDEX) { case 1 -> new RuntimeException(ORIGINAL);"
                        + " default -> new RuntimeException(\"lost\"); }"),
                new Scenario("Supplier<Throwable> source = () -> VALUE; Supplier<RuntimeException> create = "
                        + "() -> new RuntimeException(source.get());", "create.get()"),
                new Scenario("Function<Throwable,RuntimeException> create = RuntimeException::new;", "create.apply(VALUE)"),
                new Scenario("Function<Throwable,RuntimeException> create = cause -> new RuntimeException(cause);",
                        "create.apply(VALUE)"),
                new Scenario(wrapper + "Consumer<Throwable> attach = wrapper::addSuppressed; attach.accept(VALUE);", "wrapper"),
                new Scenario(wrapper + "Consumer<Throwable> attach = t -> wrapper.addSuppressed(t); attach.accept(VALUE);",
                        "wrapper"),
                new Scenario(wrapper + "Runnable attach = () -> wrapper.addSuppressed(VALUE); attach.run();", "wrapper"),
                new Scenario("private static RuntimeException convert(Throwable t) { return KEEP ?"
                        + " new RuntimeException(t) : new RuntimeException(t.getMessage()); }",
                        "Function<Throwable,RuntimeException> ref = OWNER::convert;", "ref.apply(ORIGINAL)"),
                new Scenario("private static void bind(RuntimeException x, Throwable t) { x.initCause(t); }"
                        + " private static void relay(RuntimeException x, Throwable t) { bind(x, t); }",
                        wrapper + "relay(wrapper, VALUE);", "wrapper"),
                new Scenario("private static RuntimeException attach(RuntimeException x, Throwable t)"
                        + " { x.addSuppressed(t); return x; }", wrapper + "attach(wrapper, VALUE);", "wrapper"),
                new Scenario("private static void attach(RuntimeException x, Throwable t) { x.addSuppressed(t); t = null; }",
                        wrapper + "attach(wrapper, VALUE);", "wrapper"),
                factory("private static RuntimeException wrap(Throwable t, boolean ok) { if (ok) { return new RuntimeException(t); }"
                        + " return new RuntimeException(\"lost\"); }", "wrap(ORIGINAL, KEEP)"),
                factory("private static RuntimeException wrap(Throwable t, boolean ok) { return ok ? new RuntimeException(t) :"
                        + " new RuntimeException(t.getMessage()); }", "wrap(ORIGINAL, KEEP)"),
                factory("private static RuntimeException wrap(Throwable cause, int n) { switch (n) {"
                        + " case 1: return new RuntimeException(cause); default: return new RuntimeException(\"lost\"); } }",
                        "wrap(ORIGINAL, INDEX)"),
                factory("private static RuntimeException relay(String mode, Throwable t) { return convert(mode.equals(\"save\"), t); }"
                        + " private static RuntimeException convert(boolean keep, Throwable t) { if (!keep) {"
                        + " return new RuntimeException(\"lost\"); } return new RuntimeException(t); }", "relay(MODE, ORIGINAL)"),
                constructor("public Wrapper(Throwable t, boolean keep) { super(\"outer\", keep ? t : null); }", "ORIGINAL, KEEP"),
                constructor("public Wrapper(Throwable t, boolean skip) { if (skip) { return; } initCause(t); }", "ORIGINAL, !KEEP"),
                constructor("public Wrapper(Throwable t, int index) { this(index == 1, t); }"
                        + " private Wrapper(boolean keep, Throwable t) { super(\"failed\", keep ? t : null); }", "ORIGINAL, INDEX"),
                constructor("public Wrapper(Throwable t, boolean allow) { super(\"x\", null, allow, true); addSuppressed(t); }",
                        "ORIGINAL, KEEP"),
                new Scenario("public static class Base extends RuntimeException {"
                        + " public Base(boolean allow) { super(\"x\", null, allow, false); } }"
                        + " public static class ErrorWrapper extends Base { public ErrorWrapper(boolean allow) { super(allow); } }",
                        "ErrorWrapper error = new ErrorWrapper(KEEP); error.addSuppressed(ORIGINAL);", "error"),
                constructor("public Wrapper(Throwable t, String mode) { if (mode.equals(\"save\")) { initCause(t); } }",
                        "ORIGINAL, MODE"),
                constructor("public Wrapper(Throwable t) { super(convert(t)); }"
                        + " private static Throwable convert(Throwable t) { return KEEP ? t : OTHER; }", "ORIGINAL"),
                constructor("private final Throwable detail; public Wrapper(Throwable t) { super(\"x\", KEEP ? t : null); detail = t; }",
                        "ORIGINAL"),
                constructor("private final Throwable detail; public Wrapper(Throwable t) { super(\"x\"); detail = t; }"
                        + " public Throwable getCause() { return KEEP ? detail : null; }", "ORIGINAL")));
        return samples;
    }

    @Test
    public void checksRealObjectIdentityInCausesAndSuppressedExceptions(@TempDir Path temp) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        for (Scenario scenario : cases()) {
            for (boolean keep : List.of(false, true)) {
                for (boolean saved : List.of(false, true)) {
                    String name = "WrapperCase" + sources.size() + (keep ? "Kept" : "Lost");
                    sources.put("probes/" + name + ".java", scenario.program(name, keep, saved));
                }
            }
        }
        LostExceptionCauseRule rule = new LostExceptionCauseRule();
        List<String> differences = new ArrayList<>();
        try (URLClassLoader loader = RuntimeSamples.compile(temp, sources)) {
            for (SourceFile source : RuleTests.project(sources)) {
                String name = source.path().getFileName().toString().replace(".java", "");
                IllegalStateException input = new IllegalStateException("trigger");
                try {
                    loader.loadClass("probes." + name).getMethod("run", IllegalStateException.class).invoke(null, input);
                    fail("Missing wrapper in " + name);
                } catch (InvocationTargetException failure) {
                    boolean retained = ExceptionConstructorRuntimeTest.retained(failure.getCause(), input);
                    assertThat(retained).as(name).isEqualTo(name.endsWith("Kept"));
                    if (rule.check(source).size() != (retained ? 0 : 1)) {
                        differences.add(name + " " + source.unit().findFirst(CatchClause.class)
                                .orElseThrow().getBody());
                    }
                }
            }
        }
        assertThat(differences).isEmpty();
    }
}
