package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/** Сравниваем только синтетические обёртки из этого класса с реальными ссылками Throwable в JVM. */
public class ExceptionConstructorRuntimeTest {
    @TempDir
    public Path folder;

    public record Pair(String expression, String retained, String lost) {
        public static Pair constructor(String kept, String dropped) {
            String type = "public class Wrapped extends RuntimeException { public Wrapped(Throwable failure) { %s } }";
            return new Pair("new Wrapped(ex)", type.formatted(kept), type.formatted(dropped));
        }

        public static Pair methods(String retain, String drop) {
            String type = "public class Wrapped extends RuntimeException { %s }";
            return new Pair("new Wrapped(ex)", type.formatted(retain), type.formatted(drop));
        }

        public static Pair factory(String retained, String lost) {
            String type = "public class Factory { public static RuntimeException wrap(IllegalStateException t) { %s } }";
            return new Pair("Factory.wrap(ex)", type.formatted(retained), type.formatted(lost));
        }
    }

    private static final String CLIENT = """
            package sanity;
            %s
            public class %s {
                public static void run(IllegalStateException input) {
                    try {
                        throw input;
                    } catch (IllegalStateException ex) {
                        throw %s;
                    }
                }
            }
            """;

    public static List<Pair> examples() {
        return List.of(
                Pair.constructor("super(failure);",
                        "super(failure.getMessage());"),
                Pair.constructor("super(\"error\", failure);",
                        "super(\"error\");"),
                Pair.constructor("super(\"error\", failure);",
                        "super(\"error\", null);"),
                Pair.constructor("super(failure);",
                        "super(failure.toString());"),
                Pair.constructor("super(failure);",
                        "super(\"prefix \" + failure);"),
                Pair.constructor("super(failure);",
                        "super(String.format(\"input: %s\", failure));"),
                Pair.constructor("super(failure);",
                        "super(String.valueOf(failure));"),
                Pair.constructor("super(java.util.Objects.requireNonNull(failure));",
                        "super(java.util.Objects.requireNonNull(failure).getMessage());"),
                Pair.constructor("super(\"error\", failure);",
                        "super(\"error\", new RuntimeException(\"other\"));"),
                Pair.constructor("super(\"error\"); initCause(failure);",
                        "super(\"error\"); initCause(new RuntimeException(\"other\"));"),
                Pair.constructor("super(\"error\"); this.initCause(failure);",
                        "super(\"error\"); this.initCause(null);"),
                Pair.constructor("super(\"error\"); addSuppressed(failure);",
                        "super(\"error\"); addSuppressed(new RuntimeException(\"other\"));"),
                Pair.constructor("super(\"error\"); Throwable value = failure; initCause(value);",
                        "super(\"error\"); Throwable value = new RuntimeException(); initCause(value);"),
                Pair.constructor("super(\"error\"); Throwable value = failure; initCause(value);",
                        "super(\"error\"); Throwable value = failure; value = null; initCause(value);"),
                Pair.constructor("super(\"error\"); Throwable value = failure; addSuppressed(value);",
                        "super(\"error\"); String value = failure.getMessage();"),
                Pair.constructor("super(\"outer\",new RuntimeException(failure));",
                        "super(\"outer\",new RuntimeException(failure.getMessage()));"),
                Pair.constructor("super(\"error\", failure, true, true);",
                        "super(\"error\", null, true, true);"),
                Pair.constructor("super(failure);",
                        ""),
                Pair.constructor("super(failure);",
                        "super();"),
                new Pair("new Wrapped(ex)",
                        "class Wrapped extends RuntimeException {\npublic Wrapped(Throwable failure) { super(failure); }\n}",
                        "class Wrapped extends RuntimeException {\npublic Wrapped(Throwable failure) { super(failure.getMessage()); }\n}"),
                new Pair("new Wrapped(ex)",
                        "class Wrapped extends RuntimeException {\npublic Wrapped(Throwable failure) { super(\"error\"); Throwable value = failure; initCause(value); }\n}",
                        "class Wrapped extends RuntimeException {\npublic Wrapped(Throwable failure) { super(\"error\"); Throwable value = new RuntimeException(); initCause(value); }\n}"),
                new Pair("new Wrapped(ex)",
                        "class Wrapped extends RuntimeException {\npublic Wrapped(Throwable failure) { super(\"outer\",new RuntimeException(failure)); }\n}",
                        "class Wrapped extends RuntimeException {\npublic Wrapped(Throwable failure) { super(\"outer\",new RuntimeException(failure.getMessage())); }\n}"),
                new Pair("new supporting.Wrapped(ex)",
                        "public class Wrapped extends RuntimeException {\npublic Wrapped(Throwable failure) { super(failure); }\n}",
                        "public class Wrapped extends RuntimeException {\npublic Wrapped(Throwable failure) { super(failure.getMessage()); }\n}"),
                Pair.methods("public Wrapped(Throwable original) { this(\"x\", original); } private Wrapped(String text,Throwable cause) { super(text,cause); }",
                        "public Wrapped(Throwable original) { this(\"x\", original); } private Wrapped(String text,Throwable cause) { super(text); }"),
                Pair.methods("public Wrapped(Throwable original) { this(\"x\", original); } private Wrapped(String text,Throwable cause) { super(text,cause); }",
                        "public Wrapped(Throwable original) { this(\"x\", original); } private Wrapped(String text,Throwable cause) { super(cause.getLocalizedMessage()); }"),
                Pair.methods("public Wrapped(Throwable original) { this(\"x\", original); } private Wrapped(String text,Throwable cause) { super(text,cause); }",
                        "public Wrapped(Throwable original) { this(\"x\", original); } private Wrapped(String text,Throwable cause) { super(text,new IllegalArgumentException(text)); }"),
                Pair.methods("public Wrapped(Throwable original) { this(\"x\", original); } private Wrapped(String text,Throwable cause) { super(text);initCause(cause); }",
                        "public Wrapped(Throwable original) { this(\"x\", original); } private Wrapped(String text,Throwable cause) { super(text);initCause(null); }"),
                Pair.methods("public Wrapped(Throwable failed) { this(new IllegalArgumentException(),failed); } private Wrapped(Throwable a,Throwable b) { super(b); }",
                        "public Wrapped(Throwable failed) { this(new IllegalArgumentException(),failed); } private Wrapped(Throwable a,Throwable b) { super(a); }"),
                new Pair("new Wrapped(new RuntimeException(\"else\"),ex)",
                        "public class Wrapped extends RuntimeException {\npublic Wrapped(Throwable first, Throwable second) { super(second); }\n}",
                        "public class Wrapped extends RuntimeException {\npublic Wrapped(Throwable first, Throwable second) { super(first); }\n}"),
                new Pair("new Wrapped(ex)",
                        "public class Wrapped extends Base {\npublic Wrapped(Throwable failure) { super(failure); }\n}\nclass Base extends RuntimeException { public Base(Throwable failure){ super(failure); } }",
                        "public class Wrapped extends Base {\npublic Wrapped(Throwable failure) { super(failure); }\n}\nclass Base extends RuntimeException { public Base(Throwable failure){ super(failure.getMessage()); } }"),
                new Pair("new Wrapped(ex)",
                        "public class Wrapped extends Base {\npublic Wrapped(Throwable failure) { super(failure); }\n}\nclass Base extends RuntimeException { public Base(Throwable failure){ super(\"error\"); initCause(failure); } }",
                        "public class Wrapped extends Base {\npublic Wrapped(Throwable failure) { super(failure); }\n}\nclass Base extends RuntimeException { public Base(Throwable failure){ super(\"error\"); initCause(new RuntimeException(\"other\")); } }"),
                new Pair("new Wrapped(ex)",
                        "public class Wrapped extends Base {\npublic Wrapped(Throwable failure) { super(failure); }\n}\nclass Base extends RuntimeException { public Base(Throwable failure){ super(\"outer\",new RuntimeException(failure)); } }",
                        "public class Wrapped extends Base {\npublic Wrapped(Throwable failure) { super(failure); }\n}\nclass Base extends RuntimeException { public Base(Throwable failure){ super(\"outer\",new RuntimeException(failure.getMessage())); } }"),
                Pair.methods("public Wrapped(String text){super(text);} public Wrapped(Throwable t){super(t);}",
                        "public Wrapped(String text){super(text);} public Wrapped(Throwable t){super(\"lost\");}"),
                Pair.methods("public Wrapped(Throwable general){super(general);} public Wrapped(IllegalStateException t){super(t);}",
                        "public Wrapped(Throwable general){super(general);} public Wrapped(IllegalStateException t){super(\"lost\");}"),
                Pair.methods("public Wrapped(RuntimeException t){super(t);} public Wrapped(IllegalArgumentException ex) {super(ex);}",
                        "public Wrapped(RuntimeException t){super(\"lost\");} public Wrapped(IllegalArgumentException ex) {super(ex);}"),
                Pair.methods("private final int code; public Wrapped(Throwable failure) { super(failure); this.code=5; }",
                        "private final int code; public Wrapped(Throwable failure) { super(failure.getMessage()); this.code=5; }"),
                Pair.methods("private final String detail; public Wrapped(Throwable failure) { super(failure); this.detail=failure.toString(); }",
                        "private final String detail; public Wrapped(Throwable failure) { super(failure.getMessage()); this.detail=failure.toString(); }"),
                Pair.methods("private final String detail; public Wrapped(Throwable failure) { super(failure); this.detail=\"prefix \"+failure.getMessage(); }",
                        "private final String detail; public Wrapped(Throwable failure) { super(failure.getMessage()); this.detail=\"prefix \"+failure.getMessage(); }"),
                Pair.factory("return new RuntimeException(t);",
                        "return new RuntimeException(t.getMessage());"),
                Pair.factory("return t;",
                        "return new RuntimeException(\"lost\");"),
                Pair.factory("RuntimeException value = new RuntimeException(); value.initCause(t); return value;",
                        "RuntimeException value = new RuntimeException(); return value;"),
                Pair.factory("return new RuntimeException(\"wrapped\", t);",
                        "return new RuntimeException(\"wrapped\", null);"));
    }

    public static String unique(String source, String suffix) {
        return source.replace("Wrapped", "Wrapped" + suffix)
                .replace("Factory", "Factory" + suffix).replace("Base", "Base" + suffix);
    }

    public static void add(Map<String, String> sources, Pair pair, String suffix, boolean retained) {
        String definition = retained ? pair.retained() : pair.lost();
        String type = (definition.contains("class Factory") ? "Factory" : "Wrapped") + suffix;
        boolean local = definition.startsWith("class Wrapped");
        String imports = local || pair.expression().startsWith("new supporting.") ? "" : "import supporting." + type + ";";
        String code = CLIENT.formatted(imports, suffix, unique(pair.expression(), suffix));
        if (local) {
            code += "\n" + unique(definition, suffix);
        } else {
            sources.put("supporting/" + type + ".java", "package supporting;\n" + unique(definition, suffix));
        }
        sources.put("sanity/" + suffix + ".java", code);
    }

    @Test
    public void followsRealCausesAcrossDelegatingConstructorsAndFactories() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        int count = 0;
        for (Pair example : examples()) {
            String prefix = "Case" + ++count;
            add(sources, example, prefix + "Kept", true);
            add(sources, example, prefix + "Lost", false);
        }
        LostExceptionCauseRule rule = new LostExceptionCauseRule();
        int checked = 0;
        try (URLClassLoader loader = RuntimeSamples.compile(folder, sources)) {
            for (SourceFile source : RuleTests.project(sources)) {
                if (!source.path().startsWith("sanity")) {
                    continue;
                }
                String name = source.path().getFileName().toString().replace(".java", "");
                Class<?> client = loader.loadClass("sanity." + name);
                IllegalStateException input = new IllegalStateException("trigger");
                try {
                    client.getMethod("run", IllegalStateException.class).invoke(null, input);
                    fail("Expected a wrapper from " + name);
                } catch (InvocationTargetException failure) {
                    boolean retained = retained(failure.getCause(), input);
                    assertThat(retained).as(name).isEqualTo(name.endsWith("Kept"));
                    assertThat(rule.check(source)).as(name).hasSize(retained ? 0 : 1);
                    checked++;
                }
            }
        }
        assertThat(checked).isEqualTo(count * 2);
    }

    public static boolean retained(Throwable wrapper, Throwable input) {
        ArrayDeque<Throwable> pending = new ArrayDeque<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        pending.add(wrapper);
        while (!pending.isEmpty()) {
            Throwable current = pending.removeFirst();
            if (current == input) {
                return true;
            }
            if (seen.add(current)) {
                if (current.getCause() != null) {
                    pending.addLast(current.getCause());
                }
                Collections.addAll(pending, current.getSuppressed());
            }
        }
        return false;
    }
}
