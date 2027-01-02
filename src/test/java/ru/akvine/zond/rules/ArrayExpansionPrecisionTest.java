package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepeatedGrowthCopyRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ArrayExpansionPrecisionTest {
    private static final RepeatedGrowthCopyRule RULE = new RepeatedGrowthCopyRule();
    private static final String PROGRAM = """
            import java.util.Arrays;
            import java.util.stream.IntStream;
            import static java.lang.System.arraycopy;
            class Buffer {
                public int[] build(int n, int chunk) {
                    int[] data = new int[0];
                    int[] source = new int[16];
                    %s
                    return data;
                }
                public static int[] add(int[] input, int count) {
                    return Arrays.copyOf(input, Math.addExact(count, input.length));
                }
                private int[] grow(int[] input) {
                    int[] output = new int[input.length + 1];
                    System.arraycopy(input, 0, output, 0, input.length);
                    return output;
                }
                public int[] virtual(int[] input) {
                    return Arrays.copyOf(input, input.length + 1);
                }
            }
            """;
    private static final String COPY = "data = Arrays.copyOf(data, data.length + 1);";
    private static final String SERIES = "int[] items = new int[n]; for(int j=0; j<n; j++){items[j]=j;}";

    public static List<Violation> scan(String code) {
        return RuleTests.check(RULE, PROGRAM.formatted(code.replace("COPY", COPY)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "int saved = data.length; int next = saved + 4; data = Arrays.copyOf(data, next);",
            "int[] old = data; int[] copy = Arrays.copyOfRange(old, 0, old.length + 2); data = copy;",
            "int[] old = data; data = new int[old.length + 1]; arraycopy(old, 0, data, 0, old.length);",
            "int n0 = data.length; int[] tmp = new int[n0 + 1]; System.arraycopy(data, 0, tmp, 0, n0); data = tmp;",
            "data = grow(data);",
            "data = add(data, 3);",
            "int[] backup = data; data = Arrays.copyOf(backup, data.length + source.length);",
            "if (i == data.length) { data = Arrays.copyOf(data, i + 1); }",
            "if (i % 5 == 0) { COPY }",
            "if (i == 0 || i > n/2) { COPY }",
            "if (data.length < n) { COPY }"
    })
    public void followsCopiesThroughLengthsAliasesAndHelperParameters(String body) {
        assertThat(scan("for (int i=0; i<n; i++) {" + body + "}")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "int[] old = data; data = Arrays.copyOf(old, old.length + old.length);",
            "data = add(data, 0);",
            "data = add(source, 1);",
            "data = add(data, data.length);",
            "data = virtual(data);",
            "int[] tmp = new int[data.length + 1]; System.arraycopy(source, 0, tmp, 0, data.length); data = tmp;",
            "int[] tmp = new int[data.length + 1]; System.arraycopy(data, 0, tmp, 0, 0); data = tmp;",
            "int[] tmp = new int[data.length + 1]; System.arraycopy(data, 0, source, 0, data.length); data = tmp;",
            "int[] ready = new int[0]; data = Arrays.copyOf(data, data.length + ready.length);",
            "int old = data.length; if (old < 8) { COPY }",
            "if (data.length == n) { COPY }",
            "if (i == n-1) { COPY }",
            "if (i < 1) { COPY }",
            "if (0 == i) { COPY }",
            "if (i >= n-1) { COPY }",
            "if (data.length >= n) { COPY }",
            "if (i > 0) { data = source; } COPY"
    })
    public void rejectsOtherSourcesSingleCopiesAndGeometricGrowth(String body) {
        assertThat(scan("for (int i=0; i<n; i++) {" + body + "}")).isEmpty();
    }

    @Test
    public void explainsTheAssumptionWhenTheStepComesFromTheCaller() {
        assertThat(scan("for (int i=0; i<n; i++) { data = add(data, chunk); }"))
                .singleElement().satisfies(finding -> {
                    assertThat(finding.confidence()).isEqualTo(Confidence.SUSPICION);
                    assertThat(finding.message()).contains("положительном").contains("O(N²)");
                });
    }

    @Test
    public void respectsArrayIdentityAndAliasingBeforeIteration() {
        String body = "for (int item : items) { if (item == 0) { COPY } }";
        assertThat(scan(SERIES + body)).isEmpty();
        assertThat(scan(SERIES + "int[] alias = items; Arrays.fill(alias,0);" + body)).hasSize(1);
        assertThat(scan(SERIES + "Arrays.fill(items,3);" + body)).isEmpty();
        assertThat(scan(SERIES + "Arrays.fill(items,3); modify(items);" + body)).hasSize(1);
        assertThat(scan(SERIES + "if(n>5){Arrays.fill(items,0);}" + body)).hasSize(1);
        assertThat(scan(SERIES.replace("j<n", "j<n/2") + body)).hasSize(1);
        assertThat(scan("int[] items = new int[n]; Arrays.setAll(items, i -> i);" + body)).isEmpty();
        assertThat(scan("int[] items = IntStream.range(0,n).toArray();" + body)).isEmpty();
        assertThat(scan("int[] items = IntStream.range(0,n).map(i -> i%2).toArray();" + body)).hasSize(1);
    }

    @Test
    public void whileRequiresAStableMonotoneUpdateOnEveryContinuingPath() {
        assertThat(scan("int i=0; while(i<n){if (i==2){ COPY } i++;}")).isEmpty();
        assertThat(scan("int i=n-1; while(i>=0){if (i<1){ COPY } --i;}")).isEmpty();
        assertThat(scan("int i=0; while(i<n){if (i==2){ COPY } if (skip()){continue;} i++;}")).hasSize(1);
        assertThat(scan("int i=0; while(i<n){if (i==2){ COPY } if (skip()){i=0;} i++;}")).hasSize(1);
        assertThat(scan("int j=0; while(j<n){if (j==chunk){ COPY } chunk++; j++;}")).hasSize(1);
        assertThat(scan("int i=0; while(i<n){if (i==0 || i==3){ COPY } i++;}")).hasSize(1);
    }

    @Test
    public void distinguishesAFieldFromASavedReferenceAndRespectsShadowedApis() {
        assertThat(scan("int[] saved = data; for(int i=0; i<n; i++){data=Arrays.copyOf(saved,saved.length+1);}"))
                .isEmpty();
        String code = """
                class Arrays { public static int[] copyOf(int[] src, int size) { return src; } }
                class Input {
                    public void build(int n, int[] data) {
                        for(int i=0; i<n; i++){ data=Arrays.copyOf(data, data.length+1); }
                    }
                }
                """;
        assertThat(RuleTests.lines(RULE, code)).isEmpty();
    }

    @Test
    public void preservesRepeatedZerosOfPartiallyFilledIndexArrays() {
        String partial = SERIES.replace("j<n", "j<n/2");
        assertThat(scan(partial + "for(int item:items){if(item==0){COPY}}")).hasSize(1);
        assertThat(scan(partial + "for(int item:items){if(item==3){COPY}}")).isEmpty();
        assertThat(scan(partial + "for(int item:items){if(item==n-1){COPY}}")).isEmpty();
        assertThat(scan(partial + "for(int item:items){if(item<0){COPY}}")).isEmpty();
        assertThat(scan(partial + "for(int item:items){if(item<1){COPY}}")).hasSize(1);
        assertThat(scan(partial.replace("items[j]=j", "items[j]=3") +
                "for(int item:items){if(item==3){COPY}}")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (n < 0) { return data; } for (int i = n - 1; i >= 0; i--) { if (data.length >= n) { COPY } }",
            "if (Integer.MIN_VALUE == n) { return data; } int i = n - 1; while (i >= 0) { if (n <= data.length) { COPY } --i; }",
            "for (int i = n - 1; i >= 0; i--) { if (n > 0 && data.length >= n) { COPY } }",
            "if (n >= 0) { for (int i = n - 1; i >= 0; i--) { if (data.length > n) { COPY } } }",
            "for (int i = n; i > 0; i--) { if (data.length >= n) { COPY } }",
            "int i = n; while (i >= 0) { if (n < data.length) { COPY } --i; }",
            "for (long i = n - 1L; i >= 0; i--) { if (data.length >= n) { COPY } }",
            "for (int i = source.length - 1; i >= 0; i--) { if (data.length >= source.length) { COPY } }",
            "int count = source.length; for (int i = count - 1; i >= 0; i--) { if (count <= data.length) { COPY } }"
    })
    public void anEmptyAccumulatorCannotCatchUpToTheSizeOfASafeCountdown(String body) {
        assertThat(scan(body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (int i=n-1; i>=0; i--) { if (data.length>=n) { COPY } }",
            "for (long i=n-1; i>=0; i--) { if (data.length>=n) { COPY } }",
            "int i=n-1; while (i>=0) { if (n<=data.length) { COPY } i--; }",
            "if (chunk<0) { return data; } for(int i=n-1; i>=0; i--) { if (data.length>=n) { COPY } }"
    })
    public void theWidthOfTheSubtractionDeterminesTheExceptionalInput(String loop) {
        assertThat(scan(loop)).singleElement().satisfies(finding -> {
            assertThat(finding.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(finding.message()).contains("Integer.MIN_VALUE", "переполн", "O(N²)");
        });
    }

    @Test
    public void aLongCountdownCanAlsoWrapButSafeInputsRemainExcluded() {
        String source = PROGRAM.replace("int n,", "long n,").formatted("""
                for (long i = n - 1; i >= 0; i--) {
                    if (data.length >= n) { data = Arrays.copyOf(data, data.length + 1); }
                }
                """);
        assertThat(RuleTests.check(RULE, source)).singleElement()
                .satisfies(finding -> assertThat(finding.message()).contains("Long.MIN_VALUE"));
        assertThat(RuleTests.lines(RULE, source.replace("for (long", "if (n == Long.MIN_VALUE) { return data; } for (long")))
                .isEmpty();
        long limit = Long.MIN_VALUE;
        assertThat(limit - 1).isEqualTo(Long.MAX_VALUE);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (n<0) { return data; } for (int i=n-1; i>=0; i--) { if (data.length<n) { COPY } }",
            "if (n<0) { return data; } for (int i=chunk-1; i>=0; i--) { if (data.length>=n) { COPY } }",
            "int i=n-1; i=chunk; while (i>=0) { if (data.length>=n) { COPY } --i; }",
            "for (int i=n-1; i>=0; i--) { if (data.length>=n) { COPY } n--; }",
            "data = source; for (int i=n-1; i>=0; i--) { if (data.length>=n) { COPY } }"
    })
    public void aDifferentOrMutableBoundaryStillAllowsRegularGrowth(String body) {
        assertThat(scan(body)).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("O(N²)").doesNotContain("MIN_VALUE"));
    }
}
