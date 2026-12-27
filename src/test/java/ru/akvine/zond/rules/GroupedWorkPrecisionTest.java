package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.performance.KeyDerivedValuePerRowRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class GroupedWorkPrecisionTest {
    @Test
    public void repeatedGroupIdIsIndependentOfTheCurrentRow() {
        String source = """
                import java.util.*;
                class Shipment {
                    public void ship(Map<String, List<Item>> groups) {
                        groups.forEach((code, rows) -> {
                            for (Item row : rows) {
                                send(row, UUID.nameUUIDFromBytes(code.getBytes()));
                            }
                        });
                        for (String code : groups.keySet()) {
                            for (Item row : groups.get(code)) {
                                send(row, UUID.nameUUIDFromBytes(code.getBytes(StandardCharsets.UTF_8)));
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.checkProject(new KeyDerivedValuePerRowRule(), Map.of("Shipment.java", source)))
                .extracting(issue -> issue.line()).containsExactly(6, 11);
    }

    @Test
    public void differentDataDifferentObjectsAndSingleEvaluationsAreLeftAlone() {
        String source = """
                import java.util.*;
                class Shipment {
                    public void ship(Map<String, List<Item>> groups) {
                        groups.forEach((code, rows) -> {
                            UUID id = UUID.nameUUIDFromBytes(code.getBytes());
                            for (Item row : rows) {
                                send(row, id);
                                send(row, UUID.nameUUIDFromBytes(row.data()));
                                send(row, UUID.nameUUIDFromBytes((code + row.id()).getBytes()));
                                send(row, service.nameUUIDFromBytes(code.getBytes()));
                                send(row, cache.computeIfAbsent(code, k -> UUID.nameUUIDFromBytes(code.getBytes())));
                            }
                        });
                    }
                }
                """;
        assertThat(RuleTests.checkProject(new KeyDerivedValuePerRowRule(), Map.of("Shipment.java", source))).isEmpty();
    }

    @Test
    public void mapInsideOuterRowLoopRespectsMemoizationAndHomonyms() {
        String source = """
                import java.util.*;
                class Shipment {
                    public void ship(List<Map<String, Item>> orders) {
                        for (Map<String, Item> order : orders) {
                            order.forEach((code, item) -> {
                                send(item, service.nameUUIDFromBytes(code.getBytes()));
                                send(item, cache.computeIfAbsent(code, k -> UUID.nameUUIDFromBytes(code.getBytes())));
                                send(item, UUID.nameUUIDFromBytes(code.getBytes()));
                            });
                        }
                    }
                }
                """;
        assertThat(RuleTests.checkProject(new KeyDerivedValuePerRowRule(), Map.of("Shipment.java", source)))
                .extracting(issue -> issue.line()).containsExactly(8);
    }
}
