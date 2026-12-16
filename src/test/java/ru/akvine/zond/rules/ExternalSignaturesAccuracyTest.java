package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.types.ResolvedType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.RedundantReturnCastRule;
import ru.akvine.zond.rules.logical.IncompatibleTypesRule;
import ru.akvine.zond.rules.logical.WrongEqualsCastRule;
import ru.akvine.zond.rules.support.GenericSignatures;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

public class ExternalSignaturesAccuracyTest {
    private static Path library;

    @BeforeAll
    public static void buildLibrary(@TempDir Path temp) throws IOException {
        List<String> options = new ArrayList<>(List.of("-proc:none", "-Xlint:-options", "--release", "8",
                "-d", temp.toString()));
        options.add(Files.writeString(temp.resolve("Key.java"), """
                package api;
                public class Key {
                    static { if (System.nanoTime() != 0) { throw new AssertionError("Class loaded"); } }
                    public String asText() { return ""; }
                    public boolean equals(Object input) {
                        if (!(input instanceof Key)) { return false; }
                        return this == input;
                    }
                    public int hashCode() { return 1; }
                }
                """).toString());
        options.add(Files.writeString(temp.resolve("Flexible.java"), """
                package api;
                public class Flexible {
                    public boolean equals(Object input) {
                        if (input instanceof String) { return true; }
                        if (!(input instanceof Flexible)) { return false; }
                        return this == input;
                    }
                    public int hashCode() { return 1; }
                }
                """).toString());
        options.add(Files.writeString(temp.resolve("Overloaded.java"), """
                package api;
                public class Overloaded {
                    public boolean equals(String input) { return input != null; }
                    public boolean equals(Object input) {
                        if (!(input instanceof Overloaded)) { return false; }
                        return this == input;
                    }
                    public int hashCode() { return 1; }
                }
                """).toString());
        options.add(Files.writeString(temp.resolve("Directory.java"), """
                package api;
                public interface Directory<V, K> extends java.util.Map<K, V> {}
                """).toString());
        options.add(Files.writeString(temp.resolve("IdentityFirst.java"), """
                package api;
                public class IdentityFirst {
                    public boolean equals(Object input) {
                        if (this == input) { return true; }
                        if (!(input instanceof IdentityFirst)) { return false; }
                        return hashCode() == input.hashCode();
                    }
                    public int hashCode() { return 1; }
                }
                """).toString());
        options.add(Files.writeString(temp.resolve("Registry.java"), """
                package api;
                public interface Registry<T> extends Directory<T, String> {
                    T get(Key input);
                }
                """).toString());
        options.add(Files.writeString(temp.resolve("Box.java"), """
                package api;
                public interface Box<T> {
                    T read();
                    T convert(T input);
                    <R> R infer();
                }
                """).toString());
        options.add(Files.writeString(temp.resolve("Name.java"), """
                package api;
                public interface Name { String name(); }
                """).toString());
        options.add(Files.writeString(temp.resolve("Other.java"), """
                package api;
                public interface Other { String name(); }
                """).toString());
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(String[]::new))).isZero();
        // На Windows Javassist может удерживать JAR открытым до завершения JVM.
        library = Files.createTempFile(Files.createDirectories(Path.of("build/tmp/contracts")), "signatures", ".jar");
        library.toFile().deleteOnExit();
        Path classes = temp.resolve("api");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(library));
             java.util.stream.Stream<Path> paths = Files.list(classes)) {
            for (Path path : paths.toList()) {
                out.putNextEntry(new JarEntry("api/" + path.getFileName()));
                Files.copy(path, out);
                out.closeEntry();
            }
        }
    }

    public SourceFile load(Path temp, String code, Path... libraries) throws IOException {
        Path source = Files.createTempDirectory(temp, "src");
        Files.writeString(source.resolve("Client.java"), code);
        return new FileSystemSourceLoader().load(source, path -> true, List.of(libraries), 1).sources().getFirst();
    }

    @Test
    public void usesActualEqualsGuardButRespectsOtherOverloadsAndConversions(@TempDir Path temp) throws IOException {
        SourceFile source = load(temp, """
                import api.*;
                class Client {
                    void run(Key key, Key other, Flexible flexible, Overloaded overloaded, Object possible) {
                        key.equals(other.asText());
                        key.equals(other);
                        key.equals(possible);
                        flexible.equals(other.asText());
                        overloaded.equals(other.asText());
                    }
                }
                """, library);
        assertThat(new IncompatibleTypesRule().check(source)).extracting(Violation::line).containsExactly(4);
    }

    @Test
    public void projectsReorderedArgumentsAndDoesNotConfuseValuesWithKeys(@TempDir Path temp) throws IOException {
        SourceFile source = load(temp, """
                import api.*;
                class Client {
                    void run(Directory<Key, String> ids, Key key, Flexible flexible) {
                        ids.get(key);
                        ids.containsKey(key);
                        ids.remove(key);
                        ids.get(key.asText());
                        ids.containsValue(key);
                        ids.get(flexible);
                    }
                }
                """, library);
        assertThat(new IncompatibleTypesRule().check(source)).extracting(Violation::line).containsExactly(4, 5, 6);
    }

    @Test
    public void followsTwoAncestorLinksAndKeepsSpecificOverload(@TempDir Path temp) throws IOException {
        SourceFile source = load(temp, """
                import api.*;
                class Client {
                    void run(Registry<Long> store, Key key) {
                        store.get(key);
                        store.containsKey(key);
                        store.containsValue("wrong");
                        store.get("known");
                    }
                }
                """, library);
        assertThat(new IncompatibleTypesRule().check(source)).extracting(Violation::line).containsExactly(5, 6);
    }

    @Test
    public void permitsReferenceEqualityBeforeTheTypeGuard(@TempDir Path temp) throws IOException {
        SourceFile source = load(temp, """
                import api.IdentityFirst;
                class Client {
                    boolean test(IdentityFirst value) { return value.equals("text"); }
                }
                """, library);
        assertThat(new IncompatibleTypesRule().check(source)).extracting(Violation::line).containsExactly(3);
    }

    @Test
    public void differentiatesBothRemoveSlotsAndGetOrDefault(@TempDir Path temp) throws IOException {
        SourceFile source = load(temp, """
                import api.*;
                class Client {
                    void run(Directory<Key, String> store, Key key) {
                        store.remove("name", "not a key");
                        store.containsValue("not a key");
                        store.getOrDefault("name", key);
                        store.remove("name", key);
                        store.remove(key, key);
                    }
                }
                """, library);
        assertThat(new IncompatibleTypesRule().check(source)).extracting(Violation::line).containsExactly(4, 5, 8);
    }

    @Test
    public void doesNotUseBytecodeOfAnOlderCopyOfProjectType(@TempDir Path temp) throws IOException {
        Path root = Files.createDirectory(temp.resolve("api"));
        Files.writeString(root.resolve("Key.java"), """
                package api;
                public class Key {
                    public boolean equals(Object obj) { return obj instanceof String; }
                }
                """);
        Files.writeString(root.resolve("Client.java"), """
                package api;
                class Client { boolean convert(Key key) { return key.equals("text"); } }
                """);
        List<SourceFile> sources = new FileSystemSourceLoader().load(temp, path -> true, List.of(library), 1).sources();
        for (SourceFile source : sources) {
            assertThat(new IncompatibleTypesRule().check(source)).isEmpty();
        }
    }

    @Test
    public void doesNotInferAKeyForRawWildcardOrMissingTypes(@TempDir Path temp) throws IOException {
        String code = """
                import api.*;
                class Client {
                    void run(Directory raw, Directory<Long, ?> unknown, Key key) {
                        raw.get(key);
                        unknown.get(key);
                        key.equals(key.asText());
                    }
                }
                """;
        IncompatibleTypesRule rule = new IncompatibleTypesRule();
        assertThat(rule.check(load(temp, code))).isEmpty();
        assertThat(rule.check(load(temp, code, library))).extracting(Violation::line).containsExactly(6);
    }

    @Test
    public void derivesBothParameterAndReturnFromReceiver(@TempDir Path temp) throws IOException {
        SourceFile source = load(temp, """
                import api.Box;
                class Client {
                    String format(Box<String> box) { return box.convert("value"); }
                }
                """, library);
        MethodCallExpr call = source.nodesOf(MethodCallExpr.class).getFirst();
        GenericSignatures.Signature signature = GenericSignatures.of(call).orElseThrow();
        assertThat(signature.owner()).isEqualTo("api.Box");
        assertThat(signature.parameters()).extracting(ResolvedType::describe).containsExactly("java.lang.String");
        assertThat(signature.result().describe()).isEqualTo("java.lang.String");
        assertThat(GenericSignatures.of(call)).containsSame(signature);
    }

    @Test
    public void removesOnlyExactNonPolymorphicCasts(@TempDir Path temp) throws IOException {
        SourceFile source = load(temp, """
                import api.Box;
                import java.util.StringTokenizer;
                class Client {
                    void run(Box<String> value, Box<Object> other, StringTokenizer words) {
                        String a = (String) words.nextToken();
                        String b = (String) value.read();
                        String c = (String) other.read();
                        Object d = (Object) value.read();
                        String e = (String) value.infer();
                    }
                }
                """, library);
        assertThat(new RedundantReturnCastRule().check(source)).extracting(Violation::line).containsExactly(5, 6);
    }

    @Test
    public void rejectsWrongInterfaceAfterExactRuntimeClassGuard(@TempDir Path temp) throws IOException {
        String code = """
                import api.*;
                class Client implements Name {
                    public String name() { return ""; }
                    public boolean equals(Object obj) {
                        if (obj == null || obj.getClass() != this.getClass()) { return false; }
                        return name().equals(((Other) obj).name());
                    }
                }
                """;
        WrongEqualsCastRule rule = new WrongEqualsCastRule();
        assertThat(rule.check(load(temp, code, library))).extracting(Violation::line).containsExactly(6);
        assertThat(rule.check(load(temp, code.replace("(Other)", "(Name)"), library))).isEmpty();
        assertThat(rule.check(load(temp, code))).isEmpty();
    }

    @Test
    public void ignoresNonDominatingGuardAndReassignedParameter(@TempDir Path temp) throws IOException {
        String code = """
                import api.*;
                class Client implements Name {
                    public String name() { return ""; }
                    public boolean equals(Object obj) {
                        if (obj.getClass() == getClass()) { return false; }
                        return name().equals(((Other) obj).name());
                    }
                }
                """;
        WrongEqualsCastRule rule = new WrongEqualsCastRule();
        assertThat(rule.check(load(temp, code, library))).isEmpty();
        String reassigned = code.replace("==", "!=").replace("return name()", "obj = (Other) () -> \"x\"; return name()");
        assertThat(rule.check(load(temp, reassigned, library))).isEmpty();
    }
}
