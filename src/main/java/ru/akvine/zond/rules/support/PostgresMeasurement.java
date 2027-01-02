package ru.akvine.zond.rules.support;

import ru.akvine.zond.parsers.YamlNode;

import java.util.ArrayList;
import java.util.List;

/** Только измеренные операции. EXPLAIN без ANALYZE не подтверждает ни чтения, ни записи на диск. */
public final class PostgresMeasurement {
    private static final long LARGE_VISIT = 100_000;
    private static final long LARGE_SORT_KIB = 8_192;
    private static final long MIN_TOTAL_MS = 60_000;

    private final PostgresTableStats tables;
    private long changedRows;
    private long deadRows;
    private long discarded;
    private long onDisk;
    private long repetitions;
    private long underestimated;

    public PostgresMeasurement(PostgresTableStats tables) {
        this.tables = tables;
    }

    public static List<String> reasons(YamlNode query, PostgresTableStats shared) {
        PostgresTableStats tables = query.get("tables").exists() ? new PostgresTableStats(query.get("tables")) : shared;
        PostgresMeasurement sample = new PostgresMeasurement(tables);
        YamlNode plan = query.get("plan");
        if (plan.isList() && plan.items().size() == 1) {
            plan = plan.items().getFirst();
        }
        sample.visit(plan.get("Plan"));
        return sample.summarize(query.get("stats"));
    }

    public void visit(YamlNode node) {
        if (!node.isMap()) {
            return;
        }
        String operator = node.get("Node Type").text();
        double loops = number(node, "Actual Loops");
        double rows = number(node, "Actual Rows");
        if (!operator.isBlank() && loops > 0 && rows >= 0) {
            // В EXPLAIN ANALYZE строки и отфильтрованные записи даны в среднем за один проход.
            double rejected = number(node, "Rows Removed by Filter");
            boolean selectiveScan = operator.equals("Seq Scan") && rejected * loops >= LARGE_VISIT && rejected >= 99 * rows;
            if (selectiveScan) {
                discarded = Math.max(discarded, Math.round(rejected * loops));
            }
            if (operator.equals("Sort") && node.get("Sort Space Type").is("Disk")) {
                onDisk = Math.max(onDisk, Math.round(number(node, "Sort Space Used")));
            }
            if (loops >= 1_000 && rows * loops >= LARGE_VISIT) {
                repetitions = Math.max(repetitions, Math.round(loops));
            }
            // LIMIT, EXISTS и курсор могут остановить чтение раньше ожидаемого. Обратная ошибка показательнее.
            double estimate = number(node, "Plan Rows");
            boolean undercount = estimate > 0 && rows >= 10 * estimate && rows * loops >= LARGE_VISIT;
            if (undercount) {
                underestimated = Math.max(underestimated, (long) (rows / estimate));
            }
            if (selectiveScan || undercount) {
                tables.find(node).ifPresent(table -> {
                    if (table.highChurn()) {
                        changedRows = Math.max(changedRows, table.changed());
                    }
                    if (table.highDeadShare()) {
                        deadRows = Math.max(deadRows, table.deadRows());
                    }
                });
            }
        }
        for (YamlNode child : node.get("Plans").items()) {
            visit(child);
        }
    }

    public List<String> summarize(YamlNode stats) {
        List<String> reasons = new ArrayList<>();
        if (discarded > 0) {
            reasons.add("Seq Scan отбросил около " + discarded + " строк (не менее 99 % чтений)");
        }
        if (onDisk >= LARGE_SORT_KIB) {
            reasons.add("сортировка использовала " + onDisk + " КиБ на диске");
        }
        if (repetitions > 0) {
            reasons.add("один узел выполнился " + repetitions + " раз");
        }
        if (underestimated > 0) {
            reasons.add("строк как минимум в " + underestimated + " раз больше оценки планировщика");
        }
        if (changedRows > 0) {
            reasons.add("у таблицы этого узла около " + changedRows + " изменений строк после ANALYZE");
        }
        if (deadRows > 0) {
            reasons.add("у таблицы этого узла около " + deadRows + " мёртвых версий строк");
        }
        double calls = number(stats, "calls");
        double total = number(stats, "total_exec_time");
        if (calls >= 20 && total >= MIN_TOTAL_MS && total / calls >= 250) {
            reasons.add("за " + Math.round(calls) + " вызовов в среднем " + Math.round(total / calls) + " мс на запрос");
        }
        return List.copyOf(reasons);
    }

    public static double number(YamlNode object, String field) {
        YamlNode value = object.get(field);
        if (value.scalarType() != YamlNode.ScalarType.NUMBER || value.text().length() > 32) {
            return -1;
        }
        try {
            double amount = Double.parseDouble(value.text());
            return amount >= 0 && amount <= 1e15 ? amount : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}
