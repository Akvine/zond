package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.StreamInLoopRule;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class MemoizedTraversalPrecisionTest {
    private static final String SETUP = """
            import java.util.*;
            import java.util.concurrent.ConcurrentHashMap;
            record Table(Class<?> type) {}
            class Builder {
                private final Map<Object,String> known=new ConcurrentHashMap<>();
                public void write(List<Integer> input, List<String> columns, int step, String prefix, Table table) {
                    Map<Object,String> local=new HashMap<>();
                    for(int i=0;i<input.size();i+=step){
                        List<Integer> chunk=input.subList(i,Math.min(i+step,input.size()));
                        %s
                    }
                }
                public String build(List<String> labels, Object key) {
                    StringBuilder sql=new StringBuilder();
                    sql.append(labels.stream().map(String::length).toList());
                    return sql.toString();
                }
                public String missing(List<String> labels, Object key) {
                    labels.stream().map(String::length).toList();
                    return null;
                }
            }
            """;

    public List<Violation> scan(String statement) {
        return RuleTests.check(new StreamInLoopRule(), SETUP.formatted(statement));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "known.computeIfAbsent(chunk.size(), k->build(columns,k));",
            "local.computeIfAbsent(prefix+chunk.size(), k->build(columns,k));",
            "known.computeIfAbsent(prefix+table.type().getName()+chunk.size(), k->build(columns,k));",
            "local.computeIfAbsent(Integer.toString(input.size()), k->build(columns,k));",
            "known.computeIfAbsent(chunk.size(), k->Integer.toString(columns.stream().mapToInt(String::length).sum()));",
            "known.computeIfAbsent(prefix, k->build(columns,k));"
    })
    public void suppressesOnlyRetainedNonNullValuesWithBoundedKeys(String body) {
        assertThat(scan(body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "known.computeIfAbsent(chunk.size()+i, k->build(columns,k));",
            "local.computeIfAbsent(chunk.getFirst(), k->build(columns,k));",
            "known.computeIfAbsent(chunk.size(), k->missing(columns,k));",
            "known.clear();known.computeIfAbsent(prefix, k->build(columns,k));",
            "local.remove(chunk.size());local.computeIfAbsent(chunk.size(), k->build(columns,k));",
            "Map<Object,String> fresh=new HashMap<>();fresh.computeIfAbsent(prefix, k->build(columns,k));",
            "known.computeIfAbsent(chunk.size(), k->build(columns,k));input.add(i);"
    })
    public void keepsVariableKeysEvictionsAndMissingResults(String body) {
        assertThat(scan(body)).hasSize(1);
    }

    @Test
    public void measuresFullAndPartialPagesAndAbsentKeys() {
        assertThat(loads(96, 8, false)).isOne();
        assertThat(loads(99, 8, false)).isEqualTo(2);
        assertThat(loads(99, 8, true)).isEqualTo(13);
    }

    public int loads(int size, int width, boolean missing) {
        AtomicInteger counter = new AtomicInteger();
        List<Integer> data = IntStream.range(0, size).boxed().toList();
        Map<Integer, String> cache = new HashMap<>();
        for (int from = 0; from < size; from += width) {
            List<Integer> page = data.subList(from, Math.min(from + width, size));
            cache.computeIfAbsent(page.size(), rows -> {
                counter.incrementAndGet();
                return missing ? null : rows.toString();
            });
        }
        return counter.get();
    }
}
