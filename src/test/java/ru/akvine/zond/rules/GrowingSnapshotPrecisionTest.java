package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.GrowingSnapshotRule;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class GrowingSnapshotPrecisionTest {
    private static final String PROGRAM = """
            import java.io.*;
            import java.util.*;
            import java.util.stream.Collectors;
            class Export {
                public Object build(int n, boolean detailed) {
                    StringBuilder text = new StringBuilder();
                    StringBuffer legacy = new StringBuffer();
                    StringJoiner joined = new StringJoiner(",");
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    List<Integer> ids = new ArrayList<>();
                    Set<Integer> codes = new HashSet<>();
                    Map<Integer, Integer> index = new HashMap<>();
                    Object last = null;
                    for (int i=0; i<n; i++) {
                        %s
                    }
                    return last;
                }
                public static List<Integer> snapshot(List<Integer> input) { return List.copyOf(input); }
                public static void record(List<Integer> input, int id) { input.add(id); }
            }
            """;

    public static List<Violation> scan(String code) {
        return RuleTests.check(new GrowingSnapshotRule(), PROGRAM.formatted(code));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "text.append(i); last = text.toString();",
            "last = text.append(i).toString();",
            "last = new String(legacy); legacy.append(i);",
            "text.append(i); last = String.valueOf(text);",
            "StringBuilder alias = text; alias.append(i); last = Objects.toString(text);",
            "text.append(i); last = text.subSequence(0, text.length());",
            "joined.add(String.valueOf(i)); last = joined.toString();",
            "bytes.write(i); last = bytes.toByteArray();",
            "bytes.write(i); last = bytes.toString(java.nio.charset.StandardCharsets.UTF_8);",
            "List<Integer> alias = ids; ids.add(i); last = new ArrayList<>(alias);",
            "ids.add(i); last = ids.toArray(Integer[]::new);",
            "ids.add(i); last = ids.stream().map(String::valueOf).toList();",
            "ids.add(i); last = ids.stream().collect(Collectors.toList());",
            "if(i%2==0){ids.add(i);} else {last = List.copyOf(ids);}",
            "index.put(i,i); last = List.copyOf(index.values());",
            "index.put(i,i); last = new HashMap<>(index);",
            "codes.add(i); last = Set.copyOf(codes);"
    })
    public void detectsGrowingContentAndKeepsTheObservationSite(String body) {
        assertThat(scan(body)).singleElement().satisfies(finding -> {
            assertThat(finding.ruleCode()).isEqualTo("jr:1308");
            assertThat(finding.message()).contains("O(N²)");
            assertThat(finding.line()).isEqualTo(15);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "text.append(i); last = text.toString(); text.setLength(0);",
            "text.append(i); if(text.length()>15){text.setLength(0);} last = text.toString();",
            "text.append(i); if(i==n-1){last = text.toString();}",
            "text.append(i); last = text.substring(0,1);",
            "text.append(i); last = text.length();",
            "bytes.write(i); last = bytes.toByteArray(); bytes.reset();",
            "bytes.write(new byte[8], 0, 0); last = bytes.toByteArray();",
            "ids.add(i); last = ids.stream().limit(5).toList();",
            "ids.add(i); last = Collections.unmodifiableList(ids);",
            "ids.add(i); last = List.copyOf(codes);",
            "if(ids.size()<10){ids.add(i);} last = ids.toArray();",
            "if(detailed){ids.add(i);} else {last = List.copyOf(ids);}",
            "ids.add(i); last = List.copyOf(ids); ids = new ArrayList<>();",
            "ids.add(i); last = new ArrayList<>(ids); break;",
            "ids.add(i); ids = new ArrayList<>(ids);",
            "if(i==2){ids.add(i);} last = List.copyOf(ids);",
            "codes.add(1); last = Set.copyOf(codes);",
            "index.put(0,i); last = Map.copyOf(index);",
            "index.put(i,i); last = index.keySet();",
            "index.put(i,i); last = index.get(i);"
    })
    public void avoidsConstantWindowsViewsBoundedInputsAndOneOffCopies(String body) {
        assertThat(scan(body)).isEmpty();
    }

    @Test
    public void mapCardinalityDependsOnKeyDiversity() {
        assertThat(scan("index.put(i % n, i); last = index.values().toArray();")).singleElement()
                .extracting(Violation::confidence).isEqualTo(Confidence.SUSPICION);
    }

    @Test
    public void countsTheReferencesCopiedByEachSnapshot() {
        int count = 512;
        List<Integer> ids = new ArrayList<>();
        long transferred = 0;
        for (int i=0; i<count; i++) {
            ids.add(i);
            transferred += List.copyOf(ids).size();
        }
        assertThat(transferred).isEqualTo((long) count * (count + 1) / 2);
        assertThat(List.copyOf(ids)).hasSize(count);
    }

    @Test
    public void followsTheExactHelperAndItsArguments() {
        assertThat(scan("ids.add(i); last = snapshot(ids);")).hasSize(1);
        assertThat(scan("record(ids,i); last = ids.toArray();")).hasSize(1);
        assertThat(scan("record(ids,i); last = snapshot(ids);")).hasSize(1);
        assertThat(scan("record(ids,i); last = snapshot(new ArrayList<>());")).isEmpty();
        assertThat(scan("record(new ArrayList<>(),i); last = snapshot(ids);")).isEmpty();
        String changed = PROGRAM.replace("public static void record", "public void record");
        assertThat(RuleTests.lines(new GrowingSnapshotRule(), changed.formatted(
                "record(ids,i); last = snapshot(ids);"))).isEmpty();
    }

    @Test
    public void distinguishesShortPrefixesAndOccasionalResetsFromBoundedBuffers() {
        assertThat(scan("text.append(i); if(i<10){last = text.toString();}")).isEmpty();
        assertThat(scan("if(i>=n-8){ids.add(i);} last=ids.toArray();")).isEmpty();
        assertThat(scan("text.append(i); if(i==n/2){last = text.toString();}")).isEmpty();
        assertThat(scan("ids.add(i); if(i==n/2){ids.clear();} last=ids.toArray();")).hasSize(1);
        assertThat(scan("ids.add(i); if(i%8==0){ids.clear();} last=ids.toArray();")).isEmpty();
        assertThat(scan("if(i>n/2){ids.add(i);} last=ids.toArray();")).hasSize(1);
    }
}
