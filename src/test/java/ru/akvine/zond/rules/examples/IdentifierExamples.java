package ru.akvine.zond.rules.examples;

import java.util.List;

public final class IdentifierExamples {
    private IdentifierExamples() {
    }

    public static List<RuleExample> cases() {
        String example = """
                import java.util.Set;
                record Shipment(Long orderId, Long warehouseId) {}
                class Dispatch {
                    public boolean findByOrderIds(Set<Long> orderIds, Shipment row) {
                        return orderIds.contains(row.warehouseId());
                    }
                }
                """;
        return List.of(RuleExample.pair(1289, example, example.replace("row.warehouseId()", "row.orderId()")));
    }
}
