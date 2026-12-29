package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.Parameter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

public class LambdaFactoryPrecisionTest {
    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.of(item)", "Stream.of(item, next)", "Stream.<Item>empty()", "Stream.of(items)",
            "List.of(item, next).stream()", "java.util.stream.Stream.ofNullable(item)",
            "Arrays.asList(items).stream()", "Arrays.stream(new Item[]{item})", "Arrays.stream(items, 0, 1)",
            "Collections.singletonList(new Item()).parallelStream()", "Set.of(item).stream()",
            "Optional.of(item).stream()", "Optional.ofNullable(item).stream()",
            "Optional.of(item).stream().filter(x -> true).sorted().limit(2)"
    })
    public void propagatesSingleElementTypeThroughLibraryFactories(String pipeline) {
        assertThat(inferred(pipeline + ".forEach(row -> row.mark());", "")).contains("Item");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.of(item, new Other())", "Stream.of(new int[]{1})", "Stream.of(1)",
            "Stream.of(item).map(value -> new Other())", "unknown.of(item)", "Boxes.of(item)"
    })
    public void declinesToGuessAfterConversionOrForUnrelatedFactories(String pipeline) {
        assertThat(inferred(pipeline + ".forEach(row -> {});", "")).isEmpty();
    }

    @Test
    public void localClassesAndLocalValuesShadowImports() {
        assertThat(inferred("Stream.of(item).forEach(row -> {});", "public static class Stream {}")).isEmpty();
        assertThat(inferred("Object Stream = new Object(); Stream.of(item).forEach(row -> {});", "")).isEmpty();
    }

    @Test
    public void nestedFactoryKeepsTheOriginalParameterType() {
        assertThat(inferred("Arrays.stream(items).forEach(x -> Stream.of(x).map(row -> row.mark()).toList());", ""))
                .contains("Item");
    }

    public Optional<String> inferred(String body, String nested) {
        SourceFile source = RuleTests.parse(Path.of("Input.java"), """
                import java.util.*;
                import java.util.stream.*;
                class Input {
                    public static class Item { public int mark() { return 1; } }
                    public static class Other {}
                    %s
                    public void check(Item item, Item next, Item[] items) {
                        %s
                    }
                }
                """.formatted(nested, body));
        Parameter row = source.unit().findFirst(Parameter.class, p -> "row".equals(p.getNameAsString())).orElseThrow();
        return ElementTypes.of(row).map(LocalTypes::typeName);
    }
}
