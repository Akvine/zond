package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Lombok;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

public class GeneratedAccessorsPrecisionTest {
    @TempDir
    public Path root;

    public SourceFile load(String source) throws IOException {
        Path directory = Files.createDirectories(root.resolve("sample"));
        Files.writeString(directory.resolve("Payload.java"), "package sample;\n" + source);
        return new FileSystemSourceLoader().load(root).sources().getFirst();
    }

    public Optional<String> type(SourceFile source, String value) {
        Expression argument = source.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> call.getNameAsString().equals("consume"))
                .map(call -> call.getArgument(0))
                .filter(expression -> expression.toString().equals(value))
                .findFirst().orElseThrow();
        return LocalTypes.typeOf(argument);
    }

    @Test
    public void getterSetterOverridesAcronymsAndBooleanForms() throws IOException {
        SourceFile source = load("""
                @Data @Accessors(chain=true)
                public class Payload {
                    @Getter(AccessLevel.NONE) private String secret;
                    @Setter(value=lombok.AccessLevel.NONE) private String URL;
                    private boolean isReady;
                    private Boolean available;
                    void read(Payload p) {
                        consume(p.getSecret());
                        consume(p.getURL());
                        consume(p.setURL("x"));
                        consume(p.isReady());
                        consume(p.setReady(false));
                        consume(p.getAvailable());
                        consume(p.isAvailable());
                    }
                }
                """);
        TypeDeclaration<?> declaration = source.unit().getType(0);
        assertThat(type(source, "p.getSecret()")).isEmpty();
        assertThat(type(source, "p.getURL()")).contains("String");
        assertThat(type(source, "p.setURL(\"x\")")).isEmpty();
        assertThat(type(source, "p.isReady()")).contains("boolean");
        assertThat(type(source, "p.setReady(false)")).contains("Payload");
        assertThat(type(source, "p.getAvailable()")).contains("Boolean");
        assertThat(type(source, "p.isAvailable()")).isEmpty();
        assertThat(Lombok.hasSetter(declaration, declaration.getFieldByName("URL").orElseThrow())).isFalse();
        assertThat(Lombok.hasSetter(declaration, declaration.getFieldByName("secret").orElseThrow())).isTrue();
    }

    @Test
    public void prefixesAndFieldOptionsOverrideClassDefaults() throws IOException {
        SourceFile source = load("""
                @Data @Accessors(prefix={"m", "_"}, fluent=true)
                public class Payload {
                    private String mTitle;
                    @Accessors(fluent=false,chain=true) private boolean _active;
                    @Accessors(chain=false) private int mCount;
                    private long missing;
                    void read(Payload p) {
                        consume(p.title());
                        consume(p.title("other"));
                        consume(p.isActive());
                        consume(p.setActive(true));
                        consume(p.active());
                        consume(p.count(2));
                        consume(p.missing());
                    }
                }
                """);
        assertThat(type(source, "p.title()")).contains("String");
        assertThat(type(source, "p.title(\"other\")")).contains("Payload");
        assertThat(type(source, "p.isActive()")).contains("boolean");
        assertThat(type(source, "p.setActive(true)")).contains("Payload");
        assertThat(type(source, "p.active()")).isEmpty();
        assertThat(type(source, "p.count(2)")).isEmpty();
        assertThat(type(source, "p.missing()")).isEmpty();
    }

    @Test
    public void builderUsesDeclaredEntryAndTerminalNames() throws IOException {
        SourceFile source = load("""
                @Builder(builderMethodName="prepare", buildMethodName="finish", toBuilder=true)
                public class Payload {
                    String name;
                    void read(Payload p) {
                        consume(Payload.prepare().name("a").finish());
                        consume(p.toBuilder().finish());
                        consume(Payload.builder().finish());
                        consume(Payload.prepare().build());
                    }
                }
                """);
        assertThat(type(source, "Payload.prepare().name(\"a\").finish()")).contains("Payload");
        assertThat(type(source, "p.toBuilder().finish()")).contains("Payload");
        assertThat(type(source, "Payload.builder().finish()")).isEmpty();
        assertThat(type(source, "Payload.prepare().build()")).isEmpty();
    }

    @Test
    public void sameNamedAnnotationsAndExplicitBuilderMethodsDoNotCreateSyntheticResults() throws IOException {
        SourceFile source = load("""
                import other.Data;
                @Data @Builder public class Payload {
                    private String name;
                    public static Object builder() { return null; }
                    void read(Payload p) {
                        consume(p.getName());
                        consume(Payload.builder().build());
                    }
                }
                """);
        assertThat(type(source, "p.getName()")).isEmpty();
        assertThat(type(source, "Payload.builder().build()")).isEmpty();
    }

    @Test
    public void factoryBuilderProducesTheDeclaredReturnType() throws IOException {
        SourceFile source = load("""
                public class Payload {
                    @Builder public static String text(String value) { return value; }
                    void read(Payload p) {
                        consume(Payload.builder().value("a").build());
                        consume(p.toBuilder().build());
                    }
                }
                """);
        assertThat(type(source, "Payload.builder().value(\"a\").build()")).contains("String");
        assertThat(type(source, "p.toBuilder().build()")).isEmpty();
    }
}
