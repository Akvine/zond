package ru.akvine.zond.rules;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.security.ReflectionFromRequestRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ReflectionOwnerPrecisionTest {
    private static final String REQUEST = """
            import java.nio.charset.Charset;
            import static java.nio.charset.Charset.forName;
            class Labels {
                @PostMapping("/lookup")
                public Object lookup(@RequestParam String name, Class<?> type, ClassLoader loader) throws Exception {
                    return %s;
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"Charset.forName(name)", "java.nio.charset.Charset.forName(name)", "forName(name)",
            "Charset.forName(name, Charset.defaultCharset())", "java.nio.charset.Charset.forName(name.trim())",
            "Class.forName(\"java.lang.String\")", "Class.forName(\"java.lang.Long\").getMethod(\"toString\")"})
    public void charsetSelectionAndConstantNamesDoNotReflectOnInput(String operation) {
        assertThat(RuleTests.lines(new ReflectionFromRequestRule(), REQUEST.formatted(operation))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Class.forName(name)", "java.lang.Class.forName(name, false, loader)",
            "type.getMethod(name)", "type.getDeclaredField(name)", "loader.loadClass(name)"})
    public void preservesClassLoaderAndMemberLookups(String operation) {
        assertThat(RuleTests.lines(new ReflectionFromRequestRule(), REQUEST.formatted(operation))).containsExactly(6);
    }
}
